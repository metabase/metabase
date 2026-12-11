(ns metabase-enterprise.workspaces.worktree-workspace-postgres-test
  "Two remote sync worktrees that each own a workspace for a PostgreSQL database, each with a login and a schema of its
  own, run the same transform and read their own copies."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms.core :as transforms.core]
   [metabase.util :as u]
   [metabase.workspaces.core :as workspaces]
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
              (mt/with-model-cleanup [:model/TransformRun :model/Transform :model/Table]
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
                    (doseq [worktree-id [a-id b-id]]
                      (mdb/with-worktree-scope worktree-id
                        (ws/clear-current-workspace!)))
                    (try (jdbc/execute! (admin-spec) [(format "DROP TABLE IF EXISTS public.%s" table-name)])
                         (catch Exception _))
                    (doseq [{:keys [login schema]} (vals logins)]
                      (drop-login! login schema))))))))))))

(defn- run-sql-transform!
  "Insert a transform whose query is `sql` and whose target is the table `public.<table-name>`, run it in the worktree
  with `worktree-id`, and return the transform as it is then."
  [worktree-id table-name sql]
  (mdb/with-worktree-scope worktree-id
    (let [transform (t2/insert-returning-instance!
                     :model/Transform
                     {:name   (str table-name "-" worktree-id "-" (random-uuid))
                      :source {:type :query :query (lib/native-query (mt/metadata-provider) sql)}
                      :target {:type :table :schema "public" :name table-name}})]
      (mt/with-current-user (mt/user->id :crowberto)
        (transforms.core/execute! transform {:run-method :manual :user-id (mt/user->id :crowberto)}))
      (t2/select-one :model/Transform :id (:id transform)))))

(defn- active-columns
  "The active columns of the Table with `table-id` in the worktree with `worktree-id`, as `{name base-type}`."
  [worktree-id table-id]
  (mdb/with-worktree-scope worktree-id
    (into {} (map (juxt :name :base_type)) (t2/select :model/Field :table_id table-id :active true))))

(defn- greatest-value
  "The greatest value of the numeric column `column-name` of the Table with `table-id`, by its fingerprint, in the
  worktree with `worktree-id`."
  [worktree-id table-id column-name]
  (mdb/with-worktree-scope worktree-id
    (get-in (t2/select-one-fn :fingerprint :model/Field :table_id table-id :name column-name)
            [:type :type/Number :max])))

(defn- table-active? [worktree-id table-id]
  (mdb/with-worktree-scope worktree-id
    (t2/select-one-fn :active :model/Table :id table-id)))

(deftest ^:synchronized a-run-in-a-worktree-records-its-copy-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (let [suffix     (format "%08x" (rand-int Integer/MAX_VALUE))
              table-name (str "wtws_copy_" suffix)
              login      (str "wtws_c_" suffix)
              schema     (str "ws_c_" suffix)
              transforms (atom [])
              run!       (fn [worktree-id sql]
                           (let [transform (run-sql-transform! worktree-id table-name sql)]
                             (swap! transforms conj [worktree-id transform])
                             transform))]
          (worktree.tu/with-worktree [a-id]
            (mt/with-model-cleanup [:model/TransformRun :model/Transform :model/Table]
              (try
                (let [details (create-login! login (str (random-uuid)) schema)]
                  (mdb/with-worktree-scope a-id
                    (ws/set-worktree-workspace! [{:database_id (mt/id) :schema schema :details details}])))
                (let [table-id (:target_table_id (run! a-id "SELECT 'a' AS v, 1 AS extra_col"))]
                  (testing "a run in the worktree sets the target Table, which only that worktree lists"
                    (is (pos-int? table-id))
                    (is (true? (table-active? a-id table-id)))
                    (is (false? (table-active? mdb/default-worktree-id table-id))))
                  (testing "the worktree sees the columns of its copy, and the default worktree sees none"
                    (is (= {"v" :type/Text "extra_col" :type/Integer} (active-columns a-id table-id)))
                    (is (= {} (active-columns mdb/default-worktree-id table-id))))
                  (testing "the worktree has a fingerprint of its copy, and the default worktree has none"
                    (is (= 1.0 (greatest-value a-id table-id "extra_col")))
                    (is (nil? (greatest-value mdb/default-worktree-id table-id "extra_col"))))
                  (testing "an MBQL query of the Table in the worktree reads the copy"
                    (is (= [["a" 1]]
                           (rows-in a-id #(let [mp (mt/metadata-provider)]
                                            (lib/query mp (lib.metadata/table mp table-id)))))))
                  (testing "a run in the default worktree with other columns keeps the ids, and each worktree sees its own"
                    (is (= table-id (:target_table_id (run! mdb/default-worktree-id "SELECT 'main' AS v, 2 AS main_col"))))
                    (is (true? (table-active? mdb/default-worktree-id table-id)))
                    (is (= {"v" :type/Text "main_col" :type/Integer} (active-columns mdb/default-worktree-id table-id)))
                    (is (= {"v" :type/Text "extra_col" :type/Integer} (active-columns a-id table-id))))
                  (testing "a second run in the worktree with a changed column replaces its records"
                    (ws.worktree.tu/do-with-unexpected-shared-writes
                     (fn [unexpected-writes]
                       (is (= table-id (:target_table_id (run! a-id "SELECT 'a2' AS v, 'x' AS other_col"))))
                       (testing "and the run changes no app DB row that another worktree reads"
                         (is (= #{} (unexpected-writes))))))
                    (is (= {"v" :type/Text "other_col" :type/Text} (active-columns a-id table-id)))
                    (is (= {"v" :type/Text "main_col" :type/Integer} (active-columns mdb/default-worktree-id table-id)))))
                (finally
                  (mdb/with-worktree-scope a-id
                    (ws/clear-current-workspace!))
                  (try (jdbc/execute! (admin-spec) [(format "DROP TABLE IF EXISTS public.%s" table-name)])
                       (catch Exception _))
                  (drop-login! login schema))))))))))

(defn- do-with-incremental-transform!
  "Call `f` with an incremental transform of a worktree that appends the ids of a source table, 1 to 5, to its copy of
  `public.<target>`. `f` gets a map of `:source`, the name of the source table, and functions of no arguments: `:move!`
  gives the worktree's workspace another output schema, `:run!` runs the transform as a request does, and `:target-ids`
  returns the ids that the worktree reads from its copy."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (let [suffix  (format "%08x" (rand-int Integer/MAX_VALUE))
            source  (str "wtws_source_" suffix)
            target  (str "wtws_target_" suffix)
            login   (str "wtws_i_" suffix)
            schemas [(str "ws_i_" suffix) (str "ws_j_" suffix)]]
        (worktree.tu/with-worktree [worktree-id]
          (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :schema "public" :name source :active true}
                         :model/Field {field-id :id} {:table_id table-id :name "id" :active true
                                                      :base_type :type/Integer :database_type "int4"}]
            (mt/with-model-cleanup [:model/TransformRun :model/Transform :model/Table]
              (try
                (jdbc/execute! (admin-spec)
                               [(format "CREATE TABLE public.%s AS SELECT generate_series(1, 5) AS id" source)])
                (let [details (create-login! login (str (random-uuid)) (first schemas))
                      _       (jdbc/execute! (admin-spec)
                                             [(format "CREATE SCHEMA %s AUTHORIZATION %s" (second schemas) login)])
                      own!    (fn [schema]
                                (mdb/with-worktree-scope worktree-id
                                  (ws/set-worktree-workspace!
                                   [{:database_id (mt/id) :schema schema :details details}])))
                      mp      (mt/metadata-provider)
                      _       (own! (first schemas))
                      transform-id (mdb/with-worktree-scope worktree-id
                                     (t2/insert-returning-pk!
                                      :model/Transform
                                      {:name   target
                                       :source {:type  :query
                                                :query (lib/query mp (lib.metadata/table mp table-id))
                                                :source-incremental-strategy {:type                       "checkpoint"
                                                                              :checkpoint-filter-field-id field-id}}
                                       :target {:type                        "table-incremental"
                                                :schema                      "public"
                                                :name                        target
                                                :target-incremental-strategy {:type "append"}}}))]
                  ;; the cache of the workspace does not work in a transaction: a request is not in one, and the test is
                  (mt/with-dynamic-fn-redefs [mdb/in-transaction? (constantly false)]
                    (f {:source     source
                        ;; another request, which shares no cache of the workspace with the one that runs the transform
                        :move!      (fn []
                                      (binding [workspaces/*workspace-cache* nil]
                                        (own! (second schemas))))
                        :run!       (fn []
                                      (mdb/with-worktree-scope worktree-id
                                        (workspaces/with-workspace-cache
                                          (mt/with-current-user (mt/user->id :crowberto)
                                            (transforms.core/execute! (t2/select-one :model/Transform :id transform-id)
                                                                      {:run-method :manual
                                                                       :user-id    (mt/user->id :crowberto)})))))
                        :target-ids (fn []
                                      (let [sql (format "SELECT id FROM public.%s ORDER BY id" target)]
                                        (map first (rows-in worktree-id #(mt/native-query {:query sql})))))})))
                (finally
                  (mdb/with-worktree-scope worktree-id
                    (ws/clear-current-workspace!))
                  ;; it read the rows of the test's transaction
                  (table-remapping/invalidate-database-ids!)
                  (jdbc/execute! (admin-spec) [(format "DROP TABLE IF EXISTS public.%s" source)])
                  (drop-login! login (second schemas))
                  (drop-login! login (first schemas)))))))))))

(deftest ^:synchronized a-workspace-that-moves-keeps-no-checkpoint-test
  (testing "after the workspace moves to another schema, an incremental transform writes all rows of its source there"
    (mt/test-driver :postgres
      (doseq [moment [:before-a-run :during-a-run :after-a-run]]
        (testing (name moment)
          (do-with-incremental-transform!
           (fn [{:keys [source move! run! target-ids]}]
             (run!)
             (is (= [1 2 3 4 5] (target-ids))
                 "premise: the first run writes the rows of the source")
             (let [execute-base! transforms-base.i/execute-base!
                   moved?        (atom false)
                   move!         (fn []
                                   (move!)
                                   (reset! moved? true))]
               (when (= :before-a-run moment)
                 (move!))
               (with-redefs [transforms-base.i/execute-base! (fn [& args]
                                                               (u/prog1 (apply execute-base! args)
                                                                 (when (= :during-a-run moment)
                                                                   (move!))))]
                 ;; the run that the move overlaps may fail
                 (try
                   (run!)
                   (catch Exception e
                     (when-not (= :during-a-run moment)
                       (throw e)))))
               (when (= :after-a-run moment)
                 (move!))
               (is (true? @moved?)
                   "premise: the workspace moved"))
             (jdbc/execute! (admin-spec) [(format "INSERT INTO public.%s VALUES (6)" source)])
             (run!)
             (is (= [1 2 3 4 5 6] (target-ids))))))))))

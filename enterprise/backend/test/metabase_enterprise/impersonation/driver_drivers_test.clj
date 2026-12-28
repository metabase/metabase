(ns ^:mb/driver-tests metabase-enterprise.impersonation.driver-drivers-test
  "The tests from [[metabase-enterprise.impersonation.driver-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.impersonation.driver-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.impersonation.driver-drivers-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.driver-test :as driver-test]
   [metabase-enterprise.impersonation.query-cache :as query-cache]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.actions.execution :as actions.execution]
   [metabase.actions.models :as action]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.test :as qp]
   [metabase.request.core :as request]
   [metabase.secrets.core :as secrets]
   [metabase.session.test-util :as session.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp])
  (:import
   (clojure.lang ExceptionInfo)
   (com.mchange.v2.c3p0 PooledDataSource)
   (java.sql Connection)
   (java.util.concurrent CountDownLatch)))

(set! *warn-on-reflection* true)

(def ^:private dataset-name
  "impersonation-test-data")

;; The tables of `test-data` that these tests read, in a dataset of their own. The tests grant and revoke privileges on
;; its tables, and a cloud driver shares the static `test-data` among every test run on its instance. On Redshift,
;; two test runs changing the privileges of the same table at the same time abort one of them (DEV-6946). Not being
;; static makes this dataset private to the test run.
(def ^:private impersonation-test-data
  (tx/transformed-dataset-definition
   dataset-name
   defs/test-data
   (tx/transform-dataset-only-tables "categories" "checkins" "products" "users" "venues")
   #(update % :options dissoc :static)))

(use-fixtures :each (fn [thunk]
                      (mt/dataset impersonation-test-data
                        (thunk))))

(deftest conn-impersonation-test-postgres
  (mt/test-driver :postgres
    (mt/with-premium-features #{:advanced-permissions}
      (let [db-name "conn_impersonation_test"
            details (mt/dbdef->connection-details :postgres :db {:database-name db-name})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (tx/with-temp-database! :postgres db-name
          (doseq [statement ["DROP TABLE IF EXISTS PUBLIC.table_with_access;"
                             "DROP TABLE IF EXISTS PUBLIC.table_without_access;"
                             "CREATE TABLE PUBLIC.table_with_access (x INTEGER NOT NULL);"
                             "CREATE TABLE PUBLIC.table_without_access (y INTEGER NOT NULL);"
                             "DROP ROLE IF EXISTS \"impersonation.role\";"
                             "CREATE ROLE \"impersonation.role\";"
                             "REVOKE ALL PRIVILEGES ON DATABASE \"conn_impersonation_test\" FROM \"impersonation.role\";"
                             "GRANT SELECT ON TABLE \"conn_impersonation_test\".PUBLIC.table_with_access TO \"impersonation.role\";"]]
            (jdbc/execute! spec [statement]))
          (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
            (mt/with-db database (sync/sync-database! (:id database))
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" "impersonation.role"}}
                (is (= []
                       (-> {:query "SELECT * FROM \"table_with_access\";"}
                           mt/native-query
                           mt/process-query
                           mt/rows)))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                      #"permission denied"
                                      (-> {:query "SELECT * FROM \"table_without_access\";"}
                                          mt/native-query
                                          mt/process-query
                                          mt/rows)))))))))))

(defn- assert-owns-its-secrets
  "Throw unless `details` reaches its credentials without borrowing `source-db`'s Secret rows.

  Deleting a Database deletes every Secret its details name, so a Database built from another one's `-id` references
  takes that Database's credentials down with it when it is deleted."
  [driver details source-db]
  (when-let [shared (->> (keys (secrets/secret-conn-props-by-name driver))
                         (map #(keyword (str % "-id")))
                         (filter #(some? (get details %)))
                         (filter #(= (get details %) (get (:details source-db) %)))
                         seq)]
    (throw (ex-info (str "Impersonation Database details reuse the source Database's Secret rows: " (pr-str shared)
                         ". Give `impersonation-granting-details` the credential's raw value for this driver so the"
                         " Database gets Secret rows of its own.")
                    {:driver driver, :shared-secret-properties shared}))))

(defn- impersonation-database!
  "Return a Database that reaches the current test warehouse as [[impersonation-default-user]], syncing it the first
  time it is asked for and reusing it afterwards.

  The sync is the expensive part - against the shared Redshift cluster a single `describe-database` takes ~30s - and
  every test in this namespace wants the identical Database, differing only in the roles and impersonation policies
  they set up around it. Keyed on the source Database so that a test running under a different dataset builds its own
  instead of silently reusing this one.

  Syncs through [[impersonation-granting-details]] rather than the impersonation user's own connection. That user only
  sees the tables the enclosing `with-temp-roles!` granted it - on ClickHouse it does not even exist outside that
  scope - so syncing as it would freeze whichever grant set happened to be in place when the first test ran, and every
  later test wanting a table outside that set would fail to resolve it."
  [driver]
  (let [source-db (mt/db)
        cache-key [driver (u/the-id source-db)]]
    (or (get @driver-test/impersonation-databases cache-key)
        (let [details  (driver-test/impersonation-granting-details driver source-db)
              _        (assert-owns-its-secrets driver details source-db)
              database (first (database/create-databases!
                               [(merge (t2.with-temp/with-temp-defaults :model/Database)
                                       {:engine   driver
                                        :name     (format "impersonation-%s-%d" (name driver) (u/the-id source-db))
                                        :details  details
                                        ;; some drivers, like Redshift, sync only the tables named for the dataset
                                        :settings {:database-source-dataset-name (get-in source-db [:settings :database-source-dataset-name])}})]))]
          (sync/sync-database! (:id database) {:scan :schema})
          (database/update-databases! [{:id (u/the-id database) :details (cond-> (driver-test/impersonation-details driver source-db)
                                                                           (driver/database-supports? driver :connection-impersonation-requires-role nil)
                                                                           (assoc :role (driver-test/impersonation-default-role driver)))}])
          ;; the pools opened during sync authenticate as the granting user; tests must not inherit them
          (driver/notify-database-updated driver (driver.u/lib-database (:id database)))
          (let [database (t2/select-one :model/Database :id (u/the-id database))]
            (swap! driver-test/impersonation-databases assoc cache-key database)
            database)))))

(defmacro ^:private with-impersonation-db!
  "Run `body` with the current test Database bound to [[impersonation-database!]] for [[driver/*driver*]].

  Drops that Database's connection pools on the way out. Impersonation leaves a `SET ROLE` on the session, and the
  roles a test grants are dropped when it finishes, so a pooled connection handed to the next test would still be
  scoped to a role that no longer exists. Sharing the Database is only safe because the pools are not shared with it."
  {:style/indent 0}
  [& body]
  `(let [database# (impersonation-database! driver/*driver*)]
     (try
       (mt/with-db database#
         ~@body)
       (finally
         (driver/notify-database-updated driver/*driver* database#)))))

(use-fixtures :once (fn [thunk]
                      (try
                        (thunk)
                        (finally
                          (when-let [ids (seq (map u/the-id (vals (first (reset-vals! driver-test/impersonation-databases {})))))]
                            ;; the linter's concern is a fixture racing tests that share the rows it touches; these
                            ;; ids were created by this namespace and are deleted after its last test finishes.
                            ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                            #_{:clj-kondo/ignore [:metabase/validate-deftest]}
                            (database/delete-databases! (vec ids)))))))

(deftest conn-impersonation-simple-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            checkins-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "checkins")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}
           role-b {checkins-table {}}}
          (driver-test/impersonation-default-user driver/*driver*)
          (driver-test/impersonation-default-role driver/*driver*)
          (with-impersonation-db!
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-a}}
              (is (= [[100]]
                     (mt/formatted-rows [int]
                                        (mt/run-mbql-query venues
                                          {:aggregation [[:count]]}))))
              (is (thrown?
                   java.lang.Exception
                   (mt/run-mbql-query checkins
                     {:aggregation [[:count]]}))))
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-b}}
              (is (= [[1000]]
                     (mt/formatted-rows [int]
                                        (mt/run-mbql-query checkins
                                          {:aggregation [[:count]]}))))
              (is (thrown?
                   java.lang.Exception
                   (mt/run-mbql-query venues
                     {:aggregation [[:count]]}))))))))))

(deftest a-previews-query-runs-under-the-persons-impersonation-role-test
  (testing "a preview's query runs with the role of the person previewed, though an admin started it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a       (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id     (mt/id)
                                                                               :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" role-a}}
                (mt/with-model-cleanup [:model/Session]
                  (let [admin-session (session.tu/insert-session! (mt/user->id :crowberto))
                        {:keys [token]} (session.tu/start-preview-through-endpoint! admin-session (mt/user->id :rasta))
                        as-preview    #(session.tu/as-preview token :post %1 "dataset" %2)
                        as-admin      #(client/client admin-session :post 202 "dataset" %)
                        count-of      (fn [table]
                                        (let [mp (mt/metadata-provider)]
                                          (-> (lib/query mp (lib.metadata/table mp (mt/id table)))
                                              (lib/aggregate (lib/count))
                                              (dissoc :lib/metadata))))]
                    (testing "guard: the admin, who is never impersonated, reads the table the role can't"
                      (is (= [[1000]] (-> (as-admin (count-of :checkins)) :data :rows))))
                    (testing "the preview reads the table the role can"
                      (is (= [[100]] (-> (as-preview 202 (count-of :venues)) :data :rows))))
                    (testing "the preview is refused the table the role can't"
                      (is (=? {:status "failed", :error "ERROR: permission denied for table checkins"}
                              (as-preview 400 (count-of :checkins)))))))))))))))

(deftest pooled-connections-get-impersonation-role-test
  (testing "a connection taken straight from the pool, without do-with-connection-with-options, has the current user's role"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a       (u/lower-case-en (mt/random-name))
              current-role #(-> (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id))) ["SELECT current_user AS role"])
                                first
                                :role)]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" role-a}}
                (is (= role-a (current-role))))
              (testing "the next borrower doesn't inherit the role"
                (is (not= role-a (current-role)))))))))))

(deftest pool-made-before-database-change-still-sets-role-test
  (testing "a support check that reads the Database row, as ClickHouse's version check does, sees it as the running query does, not as it was when the pool was made"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a       (u/lower-case-en (mt/random-name))
              supports?    (mt/original-fn #'driver.u/supports?)
              current-role #(-> (mt/native-query {:query "SELECT current_user AS role"})
                                mt/process-query
                                mt/rows
                                ffirst)]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (mt/with-dynamic-fn-redefs [driver.u/supports? (fn [driver feature database]
                                                               (and (or (not= feature :connection-impersonation)
                                                                        (= "checked" (some #(get-in database [% :version]) [:dbms-version :dbms_version])))
                                                                    (supports? driver feature database)))]
                (current-role)
                (mt/with-temp-vals-in-db :model/Database (mt/id) {:dbms_version {:version "checked"}}
                  (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                 :attributes     {"impersonation_attr" role-a}}
                    (is (= role-a (current-role)))))))))))))

(defn- current-role
  "The role of the session of `conn`."
  [^Connection conn]
  (:role (first (jdbc/query {:connection conn} ["SELECT current_user AS role"]))))

(deftest routed-impersonated-users-get-their-role-on-every-connection-test
  (testing "a routed user's connections to the destination have the role the router's impersonation policy gives them"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:advanced-permissions :database-routing}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a       (u/lower-case-en (mt/random-name))
              details      (:details (mt/db))]
          (tx/with-temp-roles! driver/*driver* details {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            nil
            (mt/with-temp [:model/Database router {:engine :postgres :details details}
                           :model/Database dest   {:engine :postgres :details details :name "routed-impersonated-dest"
                                                   :router_database_id (u/the-id router)}
                           :model/DatabaseRouter _ {:database_id (u/the-id router) :user_attribute "db"}]
              (try
                (mt/with-db router
                  (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (u/the-id router) :attribute "impersonation_attr"}]
                                                                 :attributes     {"impersonation_attr" role-a
                                                                                  "db"                 "routed-impersonated-dest"}}
                    (is (= role-a (ffirst (mt/rows (mt/process-query (mt/native-query {:query "SELECT current_user"})))))
                        "query processor")
                    (is (= role-a (sql-jdbc.execute/do-with-connection-with-options :postgres (u/the-id router) {} current-role))
                        "do-with-connection-with-options")
                    (is (= role-a (sql-jdbc.actions/do-with-jdbc-transaction (u/the-id router) current-role))
                        "implicit action")))
                (finally
                  (driver/notify-database-updated :postgres router)
                  (driver/notify-database-updated :postgres dest))))))))))

(deftest role-that-cannot-be-set-fails-checkout-once-test
  (testing "when the role can't be set, the caller gets that error, and the pool doesn't retry the checkout"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:advanced-permissions}
        (try
          (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                         :attributes     {"impersonation_attr" "no_such_role"}}
            (let [data-source (:datasource (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id))))
                  failed      (.getNumFailedCheckoutsDefaultUser ^PooledDataSource data-source)]
              (is (thrown-with-msg? Exception #"no_such_role"
                                    (sql-jdbc.execute/do-with-connection-with-options :postgres (mt/id) {} current-role)))
              (is (= failed (.getNumFailedCheckoutsDefaultUser ^PooledDataSource data-source)))))
          (finally
            (driver/notify-database-updated :postgres (mt/db))))))))

(deftest conn-impersonation-with-write-connection-test
  (testing "Impersonation works correctly when queries go through the write connection pool"
    (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-name    (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-name {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (mt/with-model-cleanup [:model/Database :model/Secret]
              (let [details    (driver-test/impersonation-details driver/*driver* (mt/db))
                    [database] (database/create-databases! [{:name               (mt/random-name)
                                                             :engine             driver/*driver*
                                                             :details            details
                                                             :write_data_details details
                                                             :settings           {:database-source-dataset-name dataset-name}}])]
                (try
                  (mt/with-db database
                    (when (driver/database-supports? driver/*driver* :connection-impersonation-requires-role nil)
                      (t2/update! :model/Database :id (mt/id)
                                  (assoc-in (mt/db) [:details :role] (driver-test/impersonation-default-role driver/*driver*))))
                    (sync/sync-database! (:id database) {:scan :schema})
                    (impersonation.util-test/with-impersonations!
                      {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                       :attributes     {"impersonation_attr" role-name}}
                      (testing "Read connection: impersonation restricts access as expected"
                        (is (= [[100]]
                               (mt/formatted-rows [int]
                                                  (mt/run-mbql-query venues {:aggregation [[:count]]})))))
                      (testing "Write connection: impersonation still restricts access"
                        (driver.conn/with-write-connection :action
                          (is (= [[100]]
                                 (mt/formatted-rows [int]
                                                    (mt/run-mbql-query venues {:aggregation [[:count]]}))))))
                      (testing "Write connection: impersonation blocks disallowed tables"
                        (driver.conn/with-write-connection :action
                          (is (thrown?
                               java.lang.Exception
                               (mt/run-mbql-query checkins {:aggregation [[:count]]})))))))
                  (finally
                    (database/delete-databases! [(:id database)])))))))))))

;; Proves `with-write-connection` actually routes to the write connection pool by using
;; two different Postgres users: a readonly user (for read) who is NOT a member of the
;; impersonation role, and the original superuser (for write) who can SET ROLE to anything.
;; If the write path mistakenly used the read pool, the SET ROLE would fail.
(deftest conn-impersonation-with-write-connection-test-2
  (when config/ee-available?
    (testing "Write connection is actually used: read-only user cannot SET ROLE, but write user can"
      (mt/test-driver :postgres
        (mt/with-premium-features #{:advanced-permissions :writable-connection}
          (let [details       (:details (mt/db))
                password      (:password details)
                readonly-user (u/lower-case-en (mt/random-name))
                spec          (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                venues-table  (sql.tx/qualify-and-quote :postgres dataset-name "venues")
                role-name     (u/lower-case-en (mt/random-name))]
            (try
              (driver/execute-raw-queries! :postgres spec
                                           [[(format "CREATE ROLE %s WITH LOGIN PASSWORD '%s'" readonly-user password)]
                                            [(format "GRANT USAGE ON SCHEMA public TO %s" readonly-user)]
                                            [(format "GRANT SELECT ON ALL TABLES IN SCHEMA public TO %s" readonly-user)]])
              ;; The impersonation role is granted to (:user details) — the superuser — not readonly-user.
              (tx/with-temp-roles! :postgres
                details
                {role-name {venues-table {}}}
                (:user details)
                nil
                (let [readonly-details (assoc details :user readonly-user)
                      write-details    {:user     (:user details)
                                        :password password}]
                  (mt/with-temp [:model/Database database {:engine             :postgres
                                                           :details            readonly-details
                                                           :write_data_details write-details}]
                    (mt/with-db database
                      (sync/sync-database! (:id database) {:scan :schema})
                      (impersonation.util-test/with-impersonations!
                        {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                         :attributes     {"impersonation_attr" role-name}}
                        (testing "Negative: read-only user fails because it cannot assume the impersonation role"
                          (is (thrown?
                               java.lang.Exception
                               (mt/run-mbql-query venues {:aggregation [[:count]]}))))
                        (testing "Positive: write user succeeds because it can assume the impersonation role"
                          (driver.conn/with-write-connection :action
                            (is (= [[100]]
                                   (mt/formatted-rows [int]
                                                      (mt/run-mbql-query venues {:aggregation [[:count]]})))))))))))
              (finally
                (driver/execute-raw-queries! :postgres spec
                                             [[(format "DROP OWNED BY %s" readonly-user)]
                                              [(format "DROP ROLE IF EXISTS %s" readonly-user)]])))))))))

(deftest conn-impersonation-columns-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/column-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:columns ["id" "price"]}}
           role-b {products-table {:columns ["id" "category"]}}}
          (driver-test/impersonation-default-user driver/*driver*)
          (driver-test/impersonation-default-role driver/*driver*)
          (with-impersonation-db!
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-a}}
              (is (= [[1 3]]
                     (mt/rows (mt/run-mbql-query venues {:fields [$id $price]
                                                         :filter [:= $id 1]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query venues {:fields [$id $name]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query products)))))
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-b}}
              (is (= [[1 "Gizmo"]]
                     (mt/rows (mt/run-mbql-query products {:fields [$id $category]
                                                           :filter [:= $id 1]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query products {:fields [$id $title]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query venues)))))))))))

(deftest conn-impersonation-row-level-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/rls-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:rls [:= :id 1]}}
           role-b {products-table {:rls [:= :id 1]}}}
          (driver-test/impersonation-default-user driver/*driver*)
          nil
          (with-impersonation-db!
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-a}}
              (is (= [[1 3]]
                     (mt/rows (mt/run-mbql-query venues {:fields [$id $price]}))))
              (is (= []
                     (mt/rows (mt/run-mbql-query venues {:fields [$id $price]
                                                         :filter [:= $id 2]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query products)))))
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-b}}
              (is (= [[1 "Gizmo"]]
                     (mt/rows (mt/run-mbql-query products {:fields [$id $category]}))))
              (is (= []
                     (mt/rows (mt/run-mbql-query products {:fields [$id $category]
                                                           :filter [:= $id 2]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query venues)))))))))))

(deftest conn-impersonation-column-and-row-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:test/rls-impersonation :test/column-impersonation]})
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:columns ["id" "price"]
                                 :rls [:= :id 1]}}
           role-b {products-table {:columns ["id" "category"]
                                   :rls [:= :id 1]}}}
          (driver-test/impersonation-default-user driver/*driver*)
          nil
          (with-impersonation-db!
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-a}}
              (is (= [[1 3]]
                     (mt/rows (mt/run-mbql-query venues {:fields [$id $price]}))))
              (is (= []
                     (mt/rows (mt/run-mbql-query venues {:fields [$id $price]
                                                         :filter [:= $id 2]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query venues {:fields [$id $name]})))
                  "Should throw permission denied exception")
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query products)))
                  "Should throw permission denied exception"))
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-b}}
              (is (= [[1 "Gizmo"]]
                     (mt/rows (mt/run-mbql-query products {:fields [$id $category]}))))
              (is (= []
                     (mt/rows (mt/run-mbql-query products {:fields [$id $category]
                                                           :filter [:= $id 2]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query products {:fields [$id $title]}))))
              (is (thrown?
                   clojure.lang.ExceptionInfo
                   (mt/rows (mt/run-mbql-query venues)))))))))))

(deftest conn-impersonation-sqlserver-test
  (mt/test-driver :sqlserver
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            role-a (u/lower-case-en (mt/random-name))
            ;; todo: this relies on the impersonation user being the login credential. This is not necessarily true
            ;; on sqlserver. see #60672
            impersonation-user (driver-test/impersonation-default-user driver/*driver*)
            details (:details (mt/db))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}}
          impersonation-user
          (driver-test/impersonation-default-role driver/*driver*)
          (testing "Using connection impersonation with a user that can't be impersonated returns an error"
            (mt/with-model-cleanup [:model/Database]
              (let [[database] (database/create-databases! [{:name     (mt/random-name)
                                                             :engine   driver/*driver*
                                                             :details  details
                                                             :settings {:database-source-dataset-name dataset-name}}])]
                (try
                  (mt/with-db database
                    (sync/sync-database! (:id database) {:scan :schema})
                    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                   :attributes     {"impersonation_attr" role-a}}
                      (is (thrown-with-msg?
                           clojure.lang.ExceptionInfo
                           #"Connection impersonation is enabled for this database, but no default role is found"
                           (mt/run-mbql-query venues
                             {:aggregation [[:count]]})))))
                  (finally
                    (database/delete-databases! [(:id database)]))))))
          (testing "Using connection impersonation with a default user that can't be impersonated works if an impersonation user (role) is provided"
            (mt/with-model-cleanup [:model/Database]
              (let [[database] (database/create-databases! [{:name     (mt/random-name)
                                                             :engine   driver/*driver*
                                                             :details  (merge details {:role impersonation-user})
                                                             :settings {:database-source-dataset-name dataset-name}}])]
                (try
                  (mt/with-db database
                    (sync/sync-database! (:id database) {:scan :schema})
                    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                   :attributes     {"impersonation_attr" role-a}}
                      (is (= [[100]]
                             (mt/rows
                              (mt/run-mbql-query venues
                                {:aggregation [[:count]]}))))
                      (is (thrown?
                           java.lang.Exception
                           (mt/run-mbql-query checkins
                             {:aggregation [[:count]]})))))
                  (finally
                    (database/delete-databases! [(:id database)])))))))))))

(deftest conn-impersonation-with-db-routing
  (mt/test-driver :postgres
    (mt/with-premium-features #{:advanced-permissions :database-routing}
      (let [router-db-name "db_routing_router"
            router-details (mt/dbdef->connection-details :postgres :db {:database-name router-db-name})
            router-spec    (sql-jdbc.conn/connection-details->spec :postgres router-details)
            destination-db-name "db_routing_destination"
            destination-details (mt/dbdef->connection-details :postgres :db {:database-name destination-db-name})
            destination-spec (sql-jdbc.conn/connection-details->spec :postgres destination-details)]
        (tx/with-temp-database! :postgres router-db-name
          (tx/with-temp-database! :postgres destination-db-name
            (doseq [statement ["DROP ROLE IF EXISTS \"impersonation.role\";"
                               "CREATE ROLE \"impersonation.role\";"]]
              (jdbc/execute! router-spec [statement]))
            (doseq [[spec n] [[router-spec "router"] [destination-spec "destination"]]
                    statement ["CREATE TABLE messages (user_id INTEGER NOT NULL, content TEXT NOT NULL);"
                               "GRANT SELECT ON messages to \"impersonation.role\";"
                               "CREATE POLICY \"impersonation.role\" ON messages FOR SELECT TO \"impersonation.role\" USING (user_id=1);"
                               (str
                                "INSERT INTO messages (user_id, content) VALUES "
                                (format "(1, 'hello to user 1 in the %s DB'), " n)
                                (format "(2, 'hello to user 2 in the %s DB'), " n)
                                (format "(1, 'hello to user 1 in the %s DB');" n))
                               "ALTER TABLE messages ENABLE ROW LEVEL SECURITY;"]]
              (jdbc/execute! spec [statement]))
            (mt/with-temp [:model/Database router-database {:engine :postgres, :details router-details}
                           :model/Database _ {:router_database_id (u/the-id router-database)
                                              :engine :postgres
                                              :details destination-details
                                              :name destination-db-name}]
              (mt/with-db router-database (sync/sync-database! (:id router-database))
                (testing "Database Routing OFF"
                  (testing "impersonation OFF"
                    (testing "both crowberto and rasta see all rows in the ROUTER database"
                      (is (= [[1 "hello to user 1 in the router DB"]
                              [2 "hello to user 2 in the router DB"]
                              [1 "hello to user 1 in the router DB"]]
                             (mt/with-test-user :crowberto
                               (-> {:query "SELECT * FROM \"messages\";"}
                                   mt/native-query
                                   mt/process-query
                                   mt/rows))
                             (mt/with-test-user :rasta
                               (-> {:query "SELECT * FROM \"messages\";"}
                                   mt/native-query
                                   mt/process-query
                                   mt/rows))))))
                  (testing "impersonation ON"
                    (testing "both see router DB, but crowberto sees all rows"
                      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (u/the-id router-database) :attribute "impersonation_attr"}]
                                                                     :attributes     {"impersonation_attr" "impersonation.role"}}
                        (is (= [[1 "hello to user 1 in the router DB"]
                                [2 "hello to user 2 in the router DB"]
                                [1 "hello to user 1 in the router DB"]]
                               (mt/with-test-user :crowberto
                                 (-> {:query "SELECT * FROM \"messages\";"}
                                     mt/native-query
                                     mt/process-query
                                     mt/rows))))
                        (is (= [[1 "hello to user 1 in the router DB"]
                                [1 "hello to user 1 in the router DB"]]
                               (mt/with-test-user :rasta
                                 (-> {:query "SELECT * FROM \"messages\";"}
                                     mt/native-query
                                     mt/process-query
                                     mt/rows))))))))
                (testing "Database Routing ON"
                  (mt/with-temp [:model/DatabaseRouter _ {:database_id (u/the-id router-database)
                                                          :user_attribute "db"}]
                    (met/with-user-attributes! :rasta {"db" destination-db-name}
                      (testing "impersonation OFF"
                        (mt/with-test-user :crowberto
                          (is (= [[1 "hello to user 1 in the router DB"]
                                  [2 "hello to user 2 in the router DB"]
                                  [1 "hello to user 1 in the router DB"]]
                                 (-> {:query "SELECT * FROM \"messages\";"}
                                     mt/native-query
                                     mt/process-query
                                     mt/rows)))))
                      (mt/with-test-user :rasta
                        (is (= [[1 "hello to user 1 in the destination DB"]
                                [2 "hello to user 2 in the destination DB"]
                                [1 "hello to user 1 in the destination DB"]]
                               (-> {:query "SELECT * FROM \"messages\";"}
                                   mt/native-query
                                   mt/process-query
                                   mt/rows)))))
                    (testing "impersonation ON"
                      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (u/the-id router-database) :attribute "impersonation_attr"}]
                                                                     :attributes     {"impersonation_attr" "impersonation.role"
                                                                                      "db" destination-db-name}}
                        (testing "crowberto sees all rows in the router"
                          (mt/with-test-user :crowberto
                            (is (= [[1 "hello to user 1 in the router DB"]
                                    [2 "hello to user 2 in the router DB"]
                                    [1 "hello to user 1 in the router DB"]]
                                   (-> {:query "SELECT * FROM \"messages\";"}
                                       mt/native-query
                                       mt/process-query
                                       mt/rows)))))
                        (testing "... but Rasta sees only user_id=1 rows in the destination"
                          (mt/with-test-user :rasta
                            (is (= [[1 "hello to user 1 in the destination DB"]
                                    [1 "hello to user 1 in the destination DB"]]
                                   (-> {:query "SELECT * FROM \"messages\";"}
                                       mt/native-query
                                       mt/process-query
                                       mt/rows)))))))))))))))))

(deftest conn-impersonation-test-redshift
  (mt/test-driver :redshift
    (mt/with-premium-features #{:advanced-permissions}
      (let [details (mt/dbdef->connection-details :redshift nil nil)
            spec    (sql-jdbc.conn/connection-details->spec :redshift details)
            user    (u/lower-case-en (mt/random-name))
            schema  (sql.tx/session-schema :redshift)]
        (mt/with-temp [:model/Database database {:engine :redshift, :details details}]
          (try
            (doseq [statement [(format "DROP TABLE IF EXISTS \"%s\".table_with_access;" schema)
                               (format "DROP TABLE IF EXISTS \"%s\".table_without_access;" schema)
                               (format "CREATE TABLE \"%s\".table_with_access (x INTEGER NOT NULL);" schema)
                               (format "CREATE TABLE \"%s\".table_without_access (y INTEGER NOT NULL);" schema)
                               (format "CREATE USER %s WITH PASSWORD 'abcD1234';" user)
                               (format "GRANT ALL PRIVILEGES ON SCHEMA \"%s\" TO %s;" schema user)
                               (format "REVOKE ALL PRIVILEGES ON TABLE \"%s\".table_without_access FROM %s;" schema user)
                               (format "GRANT SELECT ON TABLE \"%s\".table_with_access TO %s;" schema user)]]
              (jdbc/execute! spec statement))
            (mt/with-db database
              (sync/sync-database! (:id database) {:scan :schema})
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" user}}
                (is (= []
                       (-> {:query (format "SELECT * FROM \"%s\".table_with_access;" schema)}
                           mt/native-query
                           mt/process-query
                           mt/rows)))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                      #"permission denied for relation table_without_access"
                                      (-> {:query (format "SELECT * FROM \"%s\".table_without_access;" schema)}
                                          mt/native-query
                                          mt/process-query
                                          mt/rows)))))
            (finally
              (doseq [statement [(format "REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA \"%s\" FROM \"%s\"" schema user)
                                 (format "REVOKE ALL PRIVILEGES ON SCHEMA \"%s\" FROM \"%s\";" schema user)
                                 (format "DROP USER IF EXISTS %s;" user)]]
                (jdbc/execute! spec [statement])))))))))

(deftest conn-impersonation-test-snowflake
  (mt/test-driver :snowflake
    (mt/with-premium-features #{:advanced-permissions}
      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                     :attributes     {"impersonation_attr" "LIMITED.ROLE"}}
        ;; Test database initially has no default role set. All queries should fail, even for non-impersonated users,
        ;; since there is no way to reset the connection after impersonation is applied.
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Connection impersonation is enabled for this database, but no default role is found"
             (mt/run-mbql-query venues
               {:aggregation [[:count]]})))
        (request/as-admin
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Connection impersonation is enabled for this database, but no default role is found"
               (mt/run-mbql-query venues
                 {:aggregation [[:count]]}))))
        ;; Update the test database with a default role that has full permissions
        (t2/update! :model/Database :id (mt/id) (assoc-in (mt/db) [:details :role] "ACCOUNTADMIN"))
        (try
          ;; User with connection impersonation should not be able to query a table they don't have access to
          ;; (`LIMITED.ROLE` in CI Snowflake has no data access)
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               ;; I've seen different error messages here, not 100% sure why but the important thing is that this fails
               #"(?s)(?:SQL compilation error.*(?:(?:operation cannot be performed)|(?:Object.*does not exist or not authorized))|Cannot perform SELECT)"
               (mt/run-mbql-query venues
                 {:aggregation [[:count]]})))
          ;; Non-impersonated user should still be able to query the table
          (request/as-admin
            (is (= [100]
                   (mt/first-row
                    (mt/run-mbql-query venues
                      {:aggregation [[:count]]})))))
          (finally
            (t2/update! :model/Database :id (mt/id) (update (mt/db) :details dissoc :role))))))))

(deftest persistence-disabled-when-impersonated-test
  ;; Test explicitly with postgres since it supports persistence and impersonation
  (mt/test-driver :postgres
    (mt/with-premium-features #{:advanced-permissions}
      (mt/dataset test-data
        (mt/with-temp [:model/Card model {:type          :model
                                          :dataset_query (mt/mbql-query products)}]
          (mt/with-persistence-enabled! [persist-models!]
            (mt/as-admin (persist-models!))
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" "impersonation_role"}}
              (let [details (t2/select-one-fn :details :model/Database :id (mt/id))
                    spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
                ;; Create impersonation_role on test DB so that the non-admin can execute queries
                (doseq [statement ["DROP ROLE IF EXISTS \"impersonation_role\";"
                                   "CREATE ROLE \"impersonation_role\";"
                                   "GRANT ALL PRIVILEGES ON TABLE \"products\" to \"impersonation_role\";"]]
                  (jdbc/execute! spec [statement]))
                (try
                  (let [persisted-info (t2/select-one :model/PersistedInfo
                                                      :database_id (mt/id)
                                                      :card_id (:id model))
                        query          (mt/mbql-query nil
                                         {:aggregation  [:count]
                                          :source-table (str "card__" (:id model))})
                        impersonated-result (mt/with-test-user :rasta (qp/process-query query))
                        ;; Make sure we run admin query second to reset the DB role on the connection for other tests!
                        admin-result        (mt/as-admin (qp/process-query query))]
                    (testing "Impersonated user (rasta) does not hit the model cache"
                      (is (not (str/includes? (-> impersonated-result :data :native_form :query)
                                              (:table_name persisted-info)))
                          "Erroneously used the persisted model cache"))
                    (testing "Query from admin hits the model cache"
                      (is (str/includes? (-> admin-result :data :native_form :query)
                                         (:table_name persisted-info))
                          "Did not use the persisted model cache"))
                    (testing "Native query referencing the model via a {{#N}} template tag"
                      ;; an impersonated user only needs to be able to *read* a saved native Card that references the
                      ;; persisted Model to hit this code path
                      (mt/with-temp [:model/Card card {:dataset_query
                                                       (lib/native-query (mt/metadata-provider)
                                                                         (format "SELECT count(*) FROM {{#%d}} AS m"
                                                                                 (:id model)))}]
                        (let [run-card            #(mt/user-http-request % :post 202 (format "card/%d/query" (:id card)))
                              impersonated-result (run-card :rasta)
                              ;; Make sure we run admin query second to reset the DB role on the connection!
                              admin-result        (run-card :crowberto)]
                          (testing "Impersonated user (rasta) does not hit the model cache"
                            (is (= 200 (-> impersonated-result mt/rows ffirst)))
                            (is (not (str/includes? (-> impersonated-result :data :native_form :query)
                                                    (:table_name persisted-info)))
                                "Erroneously used the persisted model cache"))
                          (testing "Query from admin hits the model cache"
                            (is (str/includes? (-> admin-result :data :native_form :query)
                                               (:table_name persisted-info))
                                "Did not use the persisted model cache"))))))
                  (finally
                    (doseq [statement ["REVOKE ALL PRIVILEGES ON TABLE \"products\" FROM \"impersonation_role\";"
                                       "DROP ROLE IF EXISTS \"impersonation_role\";"]]
                      (jdbc/execute! spec [statement]))))))))))))

(deftest native-model-persistence-works-when-impersonation-enabled-test
  ;; Test explicitly with postgres since it supports persistence, impersonation, and impersonated native-query
  ;; validation.
  (mt/test-driver :postgres
    (mt/with-premium-features #{:advanced-permissions}
      (mt/dataset test-data
        (mt/with-persistence-enabled! [persist-models!]
          (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                         :attributes     {"impersonation_attr" "impersonation_role"}}
            (request/as-admin
              (mt/with-temp [:model/Card model {:type            :model
                                                :database_id     (mt/id)
                                                :query_type      :native
                                                :dataset_query   (mt/native-query {:query "SELECT 1 AS id"})
                                                :result_metadata [{:name      "id"
                                                                   :base_type :type/Integer}]}]
                (persist-models!)
                (is (=? {:state  "persisted"
                         :active true
                         :error  nil}
                        (t2/select-one [:model/PersistedInfo :state :active :error]
                                       :database_id (mt/id)
                                       :card_id (:id model))))))))))))

(defn do-on-all-connection-in-pool [driver db-id options f]
  (let [max-pool-size (driver.settings/jdbc-data-warehouse-max-connection-pool-size)
        ^CountDownLatch start-latch (java.util.concurrent.CountDownLatch. max-pool-size)
        ^CountDownLatch finish-latch (java.util.concurrent.CountDownLatch. max-pool-size)]
    (doseq [_i (range max-pool-size)]
      (future
        (try
          (sql-jdbc.execute/do-with-connection-with-options
           driver db-id options
           (fn [^Connection conn]
             (.countDown ^CountDownLatch start-latch)
             (when-not (.await ^CountDownLatch start-latch 30 java.util.concurrent.TimeUnit/SECONDS)
               (throw (ex-info "Timeout waiting for all connections to be acquired" {})))
             (f conn)))
          (finally
            (.countDown ^CountDownLatch finish-latch)))))
    (when-not (.await ^CountDownLatch finish-latch 60 java.util.concurrent.TimeUnit/SECONDS)
      (throw (ex-info "Timeout waiting for all futures to complete" {})))))

(deftest resilient-connection-options-test
  (testing "a connection checked out of the pool doesn't keep the role its previous borrower set"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                               :+features [:connection-impersonation]})
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (let [tables-set #(->> (driver/describe-database
                                      driver/*driver*
                                      (driver.u/ensure-lib-database (t2/select-one :model/Database :id (mt/id))))
                                     :tables
                                     (into #{}))
                    default-table-set (tables-set)]
                ;; Give the connection pool time to release any connections held by sync
                (Thread/sleep 1000)
                (do-on-all-connection-in-pool driver/*driver* (mt/id) {}
                                              (fn [^Connection conn]
                                                (driver/set-role! driver/*driver* conn role-a)))
                (is (= default-table-set (tables-set)))))))))))

(deftest nested-do-with-connection-with-options-test
  (testing "nested calls to `do-with-connection-with-options` have the correct connection options set"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                               :+features [:connection-impersonation]})
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              checkins-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "checkins")
              role-a (u/lower-case-en (mt/random-name))
              role-b (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}
             role-b {checkins-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              ;; Give the connection pool time to release any connections held by sync
              (Thread/sleep 1000)
              (do-on-all-connection-in-pool driver/*driver* (mt/id) {}
                                            (fn [^Connection conn]
                                              (driver/set-role! driver/*driver* conn role-a)))
              (is (= [[1000]]
                     ;; wrapping run-mbql-query in do-with-connection-with-options gets us a recursive connection
                     (sql-jdbc.execute/do-with-connection-with-options
                      driver/*driver* (mt/id) {}
                      (fn [^Connection _conn]
                        (mt/formatted-rows [int]
                                           (mt/run-mbql-query checkins {:aggregation [[:count]]}))))))
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" role-a}}
                (is (= [[100]]
                       (mt/formatted-rows [int]
                                          (mt/run-mbql-query venues
                                            {:aggregation [[:count]]}))))
                (is (thrown?
                     java.lang.Exception
                     (mt/run-mbql-query checkins
                       {:aggregation [[:count]]})))))))))))

(deftest impersonated-throws-without-token-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            checkins-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "checkins")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}
           role-b {checkins-table {}}}
          (driver-test/impersonation-default-user driver/*driver*)
          (driver-test/impersonation-default-role driver/*driver*)
          (with-impersonation-db!
            ;; this creates impersonations for the rasta user by default, and does `(request/with-test-user :rasta ...)`
            (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                           :attributes     {"impersonation_attr" role-a}}
              (mt/with-premium-features #{}
                (testing "impersonated user is blocked"
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                        #"Advanced Permissions is a paid feature not currently available"
                                        (mt/formatted-rows [int]
                                                           (mt/run-mbql-query venues
                                                             {:aggregation [[:count]]}))))
                  (is (thrown-with-msg? Exception
                                        #"Advanced Permissions is a paid feature not currently available"
                                        (sql-jdbc.execute/do-with-connection-with-options driver/*driver* (mt/id) nil
                                                                                          (constantly nil)))
                      "outside query processor"))
                (testing "admin should still be able to query"
                  (request/as-admin
                    (is (= [100]
                           (map
                            long
                            (mt/first-row
                             (mt/run-mbql-query venues
                               {:aggregation [[:count]]})))))))))))))))

(deftest clickhouse-double-hyphen-test
  (testing "can use impersonation on clickhouse with role containing a double hyphen (#57016)"
    (mt/test-driver :clickhouse
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a "role--with--double--hyphens"]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" role-a}}
                (is (= [[100]]
                       (mt/formatted-rows [int]
                                          (mt/run-mbql-query venues
                                            {:aggregation [[:count]]}))))
                (is (thrown?
                     java.lang.Exception
                     (mt/run-mbql-query checkins
                       {:aggregation [[:count]]})))))))))))

(deftest reject-multiple-and-non-select-statements-impersonation-test
  (testing "Impersonated native queries with multiple or non-select statements are rejected under impersonation"
    (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                             :attributes     {"impersonation_attr" role-a}}
                (testing "A single select statement works with normal impersonation"
                  (let [mp (mt/metadata-provider)
                        run-native-query (fn [table] (->> (-> (lib/query mp (lib.metadata/table mp (mt/id table)))
                                                              (lib/aggregate (lib/count)))
                                                          (qp.compile/compile-with-inline-parameters)
                                                          :query
                                                          (lib/native-query mp)
                                                          (qp/process-query)
                                                          (mt/rows)))]
                    (is (= [[100]] (run-native-query :venues)))
                    (is (thrown? java.lang.Exception (run-native-query :checkins)))))
                (testing "All other queries are rejected"
                  (are [sql] (thrown?
                              java.lang.Exception
                              (-> (lib/native-query (mt/metadata-provider) sql)
                                  (qp/process-query)
                                  (mt/rows)))
                    "SELECT ("
                    "SELECT 1; SELECT 2"
                    "SET ROLE NONE"
                    "DROP TABLE table"
                    "SET ROLE NONE; DROP TABLE table"
                    "SELECT set_config('role', 'none', false); DROP TABLE table"
                    "DO $$ BEGIN EXECUTE 'SET ROLE NONE; DROP TABLE table'; END $$;"))))))))))

(deftest cached-refusal-fails-query-like-uncached-refusal-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-model-cleanup [:model/ImpersonationQueryCache]
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (let [run-query (fn [sql]
                            (try
                              (qp/process-query (lib/native-query (mt/metadata-provider) sql))
                              (catch ExceptionInfo e
                                {:message         (ex-message e)
                                 :refusal-message (ex-message (ex-cause e))
                                 :refusal-data    (ex-data (ex-cause e))})))]
            (doseq [[result sql] [[:unparseable "SELECT ("]
                                  [:invalid "SELECT 1; SELECT 2"]
                                  [:unvalidatable (str "SELECT 1 WHERE 1 IN (" (str/join ", " (range 3000)) ")")]]]
              (testing result
                (let [sql      (str "/* " (mt/random-name) " */ " sql)
                      uncached (mt/with-dynamic-fn-redefs [query-cache/validated-query (fn [_engine _allow-write? _admin? _native validate]
                                                                                         (validate))]
                                 (run-query sql))]
                  (is (= result (get-in uncached [:refusal-data :impersonation/result])))
                  (is (= uncached (run-query sql)))
                  (is (t2/exists? :model/ImpersonationQueryCache :input_query sql))
                  (is (= uncached (run-query sql))))))))))))

(deftest reject-non-select-statements-for-admin-on-impersonated-db-test
  (testing "Admin users are also validated on impersonated databases"
    (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (with-impersonation-db!
              (impersonation.util-test/with-impersonations-for-user! :crowberto
                {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                 :attributes     {"impersonation_attr" role-a}}
                (testing "A single select statement works for admin"
                  (let [mp (mt/metadata-provider)
                        run-native-query (fn [table] (->> (-> (lib/query mp (lib.metadata/table mp (mt/id table)))
                                                              (lib/aggregate (lib/count)))
                                                          (qp.compile/compile-with-inline-parameters)
                                                          :query
                                                          (lib/native-query mp)
                                                          (qp/process-query)
                                                          (mt/rows)))]
                    (is (= [[100]] (run-native-query :venues)))))
                (testing "Invalid queries are rejected for admin too"
                  (are [sql] (thrown?
                              java.lang.Exception
                              (-> (lib/native-query (mt/metadata-provider) sql)
                                  (qp/process-query)
                                  (mt/rows)))
                    "SELECT ("
                    "SELECT 1; SELECT 2"
                    "SET ROLE NONE"
                    "DROP TABLE table"
                    "SET ROLE NONE; DROP TABLE table"
                    "SELECT set_config('role', 'none', false); DROP TABLE table"
                    "DO $$ BEGIN EXECUTE 'SET ROLE NONE; DROP TABLE table'; END $$;"))))))))))

(deftest reject-multiple-impersonated-action-write-statements-test
  (testing "Impersonated custom actions with multiple statements are rejected"
    (mt/test-drivers (mt/normal-driver-select {:+features [:connection-impersonation :actions/custom]})
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (let [granting-details (driver-test/impersonation-granting-details driver/*driver* (mt/db))
                  spec            (sql-jdbc.conn/connection-details->spec driver/*driver* granting-details)
                  role-quoted     (sql.tx/qualify-and-quote driver/*driver* role-a)]
              ;; Grant write permissions (INSERT, UPDATE, DELETE) to the impersonation role
              (jdbc/execute! spec [(format "GRANT INSERT, UPDATE, DELETE ON %s TO %s" venues-table role-quoted)]
                             {:transaction? false})
              (with-impersonation-db!
                (mt/with-actions-enabled
                  (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                 :attributes     {"impersonation_attr" role-a}}
                    (let [execute-action-with-sql
                          (fn [sql]
                            (mt/with-actions [{_card-id :id} {:type :model :dataset_query (mt/mbql-query venues)}
                                              {action-id :action-id} {:type          :query
                                                                      :name          "Test action"
                                                                      :dataset_query (update (mt/native-query {:query sql})
                                                                                             :type name)
                                                                      :database_id   (mt/id)
                                                                      :parameters    []}]
                              (actions.execution/execute-action! (action/select-action :id action-id) {})))]
                      (testing "A single write statement is allowed"
                        (is (= {:rows-affected 0}
                               (execute-action-with-sql
                                (format "UPDATE %s SET name = 'test' WHERE id = -1" venues-table)))))
                      (testing "Multiple statements are rejected"
                        (are [sql] (thrown?
                                    java.lang.Exception
                                    (execute-action-with-sql sql))
                          (format "UPDATE %s SET name = 'a' WHERE id = -1; UPDATE %s SET name = 'b' WHERE id = -1" venues-table venues-table)
                          (format "INSERT INTO %s (name) VALUES ('x'); SELECT 1;" venues-table)
                          (format "SET ROLE NONE; DELETE FROM %s WHERE id = -1;" venues-table))))))))))))))

(deftest impersonated-action-write-permission-denied-test
  (testing "An impersonated custom action whose role lacks write grants surfaces the DB permission error and leaves the row unchanged"
    (mt/test-drivers (mt/normal-driver-select {:+features [:connection-impersonation :actions/custom]})
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            ;; role-a is granted SELECT only (no INSERT/UPDATE/DELETE)
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (let [granting-details (driver-test/impersonation-granting-details driver/*driver* (mt/db))
                  spec             (sql-jdbc.conn/connection-details->spec driver/*driver* granting-details)
                  read-name        (fn [] (-> (jdbc/query spec [(format "SELECT name FROM %s WHERE id = 1" venues-table)])
                                              first :name))]
              (with-impersonation-db!
                (mt/with-actions-enabled
                  (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                 :attributes     {"impersonation_attr" role-a}}
                    (let [original-name (read-name)
                          execute-action-with-sql
                          (fn [sql]
                            (mt/with-actions [{_card-id :id} {:type :model :dataset_query (mt/mbql-query venues)}
                                              {action-id :action-id} {:type          :query
                                                                      :name          "Test action"
                                                                      :dataset_query (update (mt/native-query {:query sql})
                                                                                             :type name)
                                                                      :database_id   (mt/id)
                                                                      :parameters    []}]
                              (actions.execution/execute-action! (action/select-action :id action-id) {})))]
                      (testing "write is denied for a role with only SELECT"
                        (is (thrown-with-msg?
                             java.lang.Exception
                             #"(?i)permission denied|denied to user|not authorized"
                             (execute-action-with-sql
                              (format "UPDATE %s SET name = 'hacked' WHERE id = 1" venues-table)))))
                      (testing "the row is unchanged"
                        (is (= original-name (read-name)))))))))))))))

(deftest admins-can-run-show-timezone-statement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :postgres
                                             :+features [:connection-impersonation]})
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
            role-a (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (driver-test/impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}}
          (driver-test/impersonation-default-user driver/*driver*)
          (driver-test/impersonation-default-role driver/*driver*)
          (with-impersonation-db!
            (let [impersonation-setup {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                       :attributes     {"impersonation_attr" role-a}}]
              (testing "A SHOW TIMEZONE statement works for admin"
                (impersonation.util-test/with-impersonations-for-user! :crowberto impersonation-setup
                  (is (= [["UTC"]]
                         (-> (lib/native-query (mt/metadata-provider) "SHOW TIMEZONE")
                             (qp/process-query)
                             (mt/rows))))))
              (testing "A SHOW TIMEZONE statement errors for non-admin"
                (impersonation.util-test/with-impersonations! impersonation-setup
                  (is (thrown-with-msg?
                       java.lang.Exception
                       #"Invalid impersonated native query. Must be a single select statement."
                       (-> (lib/native-query (mt/metadata-provider) "SHOW TIMEZONE")
                           (qp/process-query)
                           (mt/rows)))))))))))))

(deftest ^:parallel validate-impersonated-query-is-enforced-for-all-impersonation-drivers-test
  (testing "every driver that supports connection-impersonation enforces the single-statement guard (SEC-1189)"
    (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
      (let [query (fn [sql] {:lib/type :mbql/query :stages [{:lib/type :mbql.stage/native :native sql}]})]
        (testing "a multi-statement native query is rejected"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"single select statement"
               (driver/validate-impersonated-query driver/*driver* (query "SELECT 1; SELECT 2")))))
        (testing "a single select statement is still allowed"
          (let [result (driver/validate-impersonated-query :mysql (query "SELECT 1"))]
            (is (map? result))
            (is (string? (get-in result [:stages 0 :native])))))))))

(deftest impersonation-skips-native-validation-on-non-impersonating-driver-test
  (testing "a driver without :connection-impersonation never switches roles, so a policy on it does not validate (or refuse) native SQL"
    ;; `set-role-if-supported!` is gated on the same feature check, so on such a driver everyone runs as the full
    ;; connection user regardless of the policy. H2 also has no SQLGlot dialect, so if the validator ran here it
    ;; would refuse every non-admin native query outright.
    (mt/test-driver :h2
      (mt/with-premium-features #{:advanced-permissions}
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (is (= [[1]]
                 (mt/rows (qp/process-query (lib/native-query (mt/metadata-provider) "SELECT 1"))))))))))

(deftest ^:parallel impersonated-native-single-statement-enforced-for-all-drivers-test
  (testing "a multi-statement native query is rejected for every driver that advertises connection impersonation"
    (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
      (mt/with-premium-features #{:advanced-permissions}
        ;; Validation is pure parsing, so this exercises each driver's dialect and the shared `:sql`
        ;; validator without needing a live warehouse round-trip.
        (let [validate (fn [sql]
                         (try
                           (driver/validate-impersonated-query
                            driver/*driver* (lib/native-query meta/metadata-provider sql))
                           :accepted
                           (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
          (testing "a plain single SELECT is accepted"
            (is (= :accepted (validate "SELECT 1"))))
          (testing "a second statement is rejected"
            (is (= qp.error-type/invalid-query (validate "SELECT 1; DROP TABLE t"))))
          (testing "a bare role-switch is rejected"
            (is (= qp.error-type/invalid-query (validate "SET ROLE NONE")))))))))

(deftest impersonated-native-multi-statement-rejected-test
  (testing "a non-admin's multi-statement native query is rejected, comment-nested separator and all"
    ;; End-to-end check that the rejection holds through the real QP preprocess chain, and that it happens
    ;; *before* execution: we ask the warehouse directly rather than trusting the QP status, so that a
    ;; refactor moving validation after execution begins would fail here.
    (mt/test-drivers (mt/normal-driver-select {:+parent :postgres
                                               :+features [:connection-impersonation]})
      (mt/with-premium-features #{:advanced-permissions}
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* dataset-name "venues")
              role-a       (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (driver-test/impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (driver-test/impersonation-default-user driver/*driver*)
            (driver-test/impersonation-default-role driver/*driver*)
            (let [granting-details (driver-test/impersonation-granting-details driver/*driver* (mt/db))
                  spec             (sql-jdbc.conn/connection-details->spec driver/*driver* granting-details)
                  ;; The second statement creates a table instead of changing data: whether that table
                  ;; exists afterwards is the ground truth for "a second statement ran", and observing it
                  ;; costs no existing row. The impersonated role is granted nothing but `venues`, so the
                  ;; table can only appear if the statement ran as the connection user.
                  check-table      (str "mb_single_stmt_check_" (u/lower-case-en (mt/random-name)))
                  check-table?     (fn []
                                     (boolean (seq (jdbc/query spec ["SELECT 1 FROM information_schema.tables WHERE table_name = ?"
                                                                     check-table]))))
                  ;; 101 tuples push the VALUES list past the collapse threshold, and the 102nd opens a
                  ;; line comment that unbalances the JVM-side paren scan — so the collapsed form reads as
                  ;; one SELECT while the real input is two statements. Parsing the real input catches it.
                  sql              (str "SELECT * FROM (VALUES " (str/join "," (repeat 101 "(1)"))
                                        ",( -- ((\n 1 )) t ; SET ROLE NONE ; CREATE TABLE " check-table
                                        " (id integer) --)) t")]
              (mt/with-temp [:model/Database database {:engine  driver/*driver*
                                                       :details (driver-test/impersonation-details driver/*driver* (mt/db))}]
                (mt/with-db database
                  (when (driver/database-supports? driver/*driver* :connection-impersonation-requires-role nil)
                    (t2/update! :model/Database :id (mt/id) (assoc-in (mt/db) [:details :role] (driver-test/impersonation-default-role driver/*driver*))))
                  (sync/sync-database! (:id database) {:scan :schema})
                  (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                                 :attributes     {"impersonation_attr" role-a}}
                    (try
                      (testing "the query is rejected"
                        (is (thrown-with-msg?
                             clojure.lang.ExceptionInfo
                             #"(?i)single select statement|reduce the size"
                             (-> (lib/native-query (mt/metadata-provider) sql)
                                 (qp/process-query)
                                 (mt/rows)))))
                      (testing "the warehouse never saw the second statement"
                        (is (not (check-table?))))
                      (finally
                        (jdbc/execute! spec [(format "DROP TABLE IF EXISTS %s" check-table)])))))))))))))

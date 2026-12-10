(ns ^:mb/driver-tests metabase-enterprise.impersonation.driver-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.impersonation.driver-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.impersonation.driver-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.db :as impersonation.db]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase-enterprise.impersonation.middleware :as impersonation.middleware]
   [metabase-enterprise.impersonation.query-cache :as query-cache]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.actions.execution :as actions.execution]
   [metabase.actions.models :as action]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc.actions :as sql-jdbc.actions]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.error-type :as qp.error-type]
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.request.core :as request]
   [metabase.secrets.core :as secrets]
   [metabase.session.test-util :as session.tu]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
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

(deftest ^:parallel connection-impersonation-role-test
  (testing "Returns nil when no impersonations are in effect"
    (mt/with-test-user :rasta
      (is (nil? (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))

(deftest connection-impersonation-role-test-2
  (testing "Correctly fetches the impersonation when one is in effect"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      (is (= "impersonation_role"
             (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))

(deftest impersonations-looked-up-once-per-query-processor-run-test
  (testing "Within a query processor run, the user's impersonations on a database are read from the app DB once"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      (let [lookups      (atom 0)
            group-ids    (mt/original-fn #'impersonation.db/group-ids-for-user)
            role-3-times #(vec (repeatedly 3 (fn [] (impersonation.driver/connection-impersonation-role (mt/id)))))]
        (mt/with-dynamic-fn-redefs [impersonation.db/group-ids-for-user (fn [user-id]
                                                                          (swap! lookups inc)
                                                                          (group-ids user-id))]
          (is (= ["impersonation_role" "impersonation_role" "impersonation_role"]
                 (qp.store/with-metadata-provider (mt/id) (role-3-times))))
          (is (= 1 @lookups))
          (testing "outside a run, every call reads the app DB"
            (reset! lookups 0)
            (role-3-times)
            (is (= 3 @lookups))))))))

(deftest impersonations-cached-per-user-within-a-query-processor-run-test
  (testing "Within one query processor run, a second user does not get the first user's impersonations"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      (qp.store/with-metadata-provider (mt/id)
        (is (= "impersonation_role" (impersonation.driver/connection-impersonation-role (mt/id))))
        (mt/with-test-user :lucky
          (is (nil? (impersonation.driver/connection-impersonation-role (mt/id)))))))))

(deftest impersonation-enabled-looked-up-once-per-query-processor-run-test
  (testing "Within a query processor run, whether a database has impersonations is read from the app DB once"
    (mt/with-premium-features #{:advanced-permissions}
      (let [lookups (atom 0)
            exists? (mt/original-fn #'impersonation.db/impersonation-exists-for-database?)]
        (mt/with-dynamic-fn-redefs [impersonation.db/impersonation-exists-for-database? (fn [db-id]
                                                                                          (swap! lookups inc)
                                                                                          (exists? db-id))]
          (qp.store/with-metadata-provider (mt/id)
            (dotimes [_ 3] (impersonation.driver/impersonation-enabled-for-db? (mt/id))))
          (is (= 1 @lookups))
          (testing "outside a run, every call reads the app DB"
            (reset! lookups 0)
            (dotimes [_ 3] (impersonation.driver/impersonation-enabled-for-db? (mt/id)))
            (is (= 3 @lookups))))))))

(deftest connection-impersonation-role-test-3
  (testing "Throws exception if multiple conflicting impersonations are in effect"
    ;; Use nested `with-impersonations!` macros so that different groups are used
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr_1"}]
                                                   :attributes     {"impersonation_attr_1" "impersonation_role_1"}}
      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr_2"}]
                                                     :attributes     {"impersonation_attr_2" "impersonation_role_2"}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Multiple conflicting connection impersonation policies found for current user"
             (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider)))))))))

(deftest connection-impersonation-role-test-4
  (testing "Returns nil if the permissions in another group supersede the impersonation"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      ;; `with-impersonations!` creates a new group and revokes data perms in `all users`, so if we re-grant data perms
      ;; for all users, it should supersede the impersonation policy in the new group
      (mt/with-full-data-perms-for-all-users!
        (is (nil? (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider)))))))))

(deftest connection-impersonation-role-test-5
  (testing "Returns nil for superuser, even if they are in a group with an impersonation policy defined"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      (request/as-admin
        (is (nil? (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider)))))))))

(deftest connection-impersonation-role-test-6
  (testing "Does not throw an exception if passed a nil `database-or-id`"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" "impersonation_role"}}
      (is (nil? (impersonation.driver/connection-impersonation-role nil))))))

(deftest connection-impersonation-role-test-7
  (testing "Throws an exception if impersonation should be enforced, but the user doesn't have the required attribute"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {}}
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"User does not have attribute required for connection impersonation."
           (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))

(deftest connection-impersonation-role-test-8
  (testing "Throws an exception if impersonation should be enforced, but the user's attribute is not a single string"
    (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                   :attributes     {"impersonation_attr" ["one" "two" "three"]}}
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Connection impersonation attribute is invalid: role must be a single non-empty string."
           (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))

(deftest connection-impersonation-role-test-9
  (testing "Throws an exception if sandboxing policies are also defined for the current user on the DB"
    (mt/with-premium-features #{:advanced-permissions}
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)}}}
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (mt/with-test-user :rasta
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Conflicting sandboxing and impersonation policies found."
                 (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider)))))))))))

(deftest connection-impersonation-role-test-10
  (testing "Rejects a role attribute equal to the driver's default-role sentinel (case-insensitively)"
    (with-redefs [driver.sql/default-database-role (constantly "NONE")]
      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                     :attributes     {"impersonation_attr" "none"}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Connection impersonation attribute is invalid: role must not be the database default role."
             (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))
      (testing "but a normal role value is still returned unchanged"
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (is (= "impersonation_role"
                 (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))))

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

(defmulti impersonation-default-user
  "The database user that will be for the impersonation connection"
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod impersonation-default-user :default
  [driver]
  (tx/db-test-env-var driver :user))

(defmethod impersonation-default-user :postgres
  [_driver]
  (tx/db-test-env-var :postgresql :user))

(defmethod impersonation-default-user :snowflake
  [_driver]
  ;; the env var is 'METABASE CI' but it needs to be 'METABASECI' when setting
  ;; the role in this test (and from the snowflake console)
  "METABASECI")

;; Need to use a new user for clickhouse because the 'default' user is read only
;; Need to use a non-superuser for mysql and sqlserver
(doseq [driver [:clickhouse :mysql :sqlserver]]
  (defmethod impersonation-default-user driver
    [_driver]
    "default_impersonation_user"))

(defmulti impersonation-default-role
  "The default role that will be used for the impersonation connection"
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod impersonation-default-role :default
  [_driver]
  nil)

(defmethod impersonation-default-role :mysql
  [_driver]
  "default_impersonation_role")

(defmethod impersonation-default-role :sqlserver
  [driver]
  (impersonation-default-user driver))

(defmethod impersonation-default-role :snowflake
  [_driver]
  "ACCOUNTADMIN")

(defn- snowflake-key-details
  "`details` with the private key supplied outright rather than by reference.

  Details read back from the app DB carry the key only as a `:private-key-id` pointing at a Secret row owned by that
  Database. A second Database inserted with the same id shares the row, so deleting either one deletes the key both
  authenticate with."
  [driver details]
  (merge (dissoc details :private-key-id)
         {:private-key-options "uploaded"
          :private-key-value   (mt/priv-key->base64-uri (tx/db-test-env-var-or-throw driver :private-key))
          :use-password        false}))

(defmulti impersonation-granting-details
  "The database details that will be used to create roles and grant them permissions"
  {:arglists '([driver db])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod impersonation-granting-details :default
  [_driver {:keys [details]}]
  details)

(defmethod impersonation-granting-details :snowflake
  [driver {:keys [details]}]
  (assoc (snowflake-key-details driver details) :role "ACCOUNTADMIN"))

(defmulti impersonation-details
  "The database details that will be used for the impersonation connection"
  {:arglists '([driver db])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod impersonation-details :default
  [driver {:keys [details]}]
  (assoc details :user (impersonation-default-user driver)))

(defmethod impersonation-details :sqlserver
  [driver {:keys [details]}]
  (assoc details :role (impersonation-default-user driver)))

(defmethod impersonation-details :snowflake
  [driver {:keys [details]}]
  (snowflake-key-details driver details))

(defmethod impersonation-details :postgres
  [_driver {:keys [details]}]
  details)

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

(def ^:private impersonation-databases
  "Databases built by [[impersonation-database!]], keyed by `[driver source-database-id]`.

  Emptied by the `:once` fixture below, which deletes whatever ended up in here."
  (atom {}))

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
    (or (get @impersonation-databases cache-key)
        (let [details  (impersonation-granting-details driver source-db)
              _        (assert-owns-its-secrets driver details source-db)
              database (first (database/create-databases!
                               [(merge (t2.with-temp/with-temp-defaults :model/Database)
                                       {:engine  driver
                                        :name    (format "impersonation-%s-%d" (name driver) (u/the-id source-db))
                                        :details details})]))]
          (sync/sync-database! (:id database) {:scan :schema})
          (database/update-databases! [{:id (u/the-id database) :details (cond-> (impersonation-details driver source-db)
                                                                           (driver/database-supports? driver :connection-impersonation-requires-role nil)
                                                                           (assoc :role (impersonation-default-role driver)))}])
          ;; the pools opened during sync authenticate as the granting user; tests must not inherit them
          (driver/notify-database-updated driver (driver.u/lib-database (:id database)))
          (let [database (t2/select-one :model/Database :id (u/the-id database))]
            (swap! impersonation-databases assoc cache-key database)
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
                          (when-let [ids (seq (map u/the-id (vals (first (reset-vals! impersonation-databases {})))))]
                            ;; the linter's concern is a fixture racing tests that share the rows it touches; these
                            ;; ids were created by this namespace and are deleted after its last test finishes.
                            ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                            #_{:clj-kondo/ignore [:metabase/validate-deftest]}
                            (database/delete-databases! (vec ids)))))))

(deftest conn-impersonation-simple-test
  (mt/test-drivers (mt/normal-drivers-with-feature :connection-impersonation)
    (mt/with-premium-features #{:advanced-permissions}
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            checkins-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "checkins")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}
           role-b {checkins-table {}}}
          (impersonation-default-user driver/*driver*)
          (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a       (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a       (u/lower-case-en (mt/random-name))
              current-role #(-> (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (mt/id))) ["SELECT current_user AS role"])
                                first
                                :role)]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a       (u/lower-case-en (mt/random-name))
              supports?    (mt/original-fn #'driver.u/supports?)
              current-role #(-> (mt/native-query {:query "SELECT current_user AS role"})
                                mt/process-query
                                mt/rows
                                ffirst)]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a       (u/lower-case-en (mt/random-name))
              details      (:details (mt/db))]
          (tx/with-temp-roles! driver/*driver* details {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-name    (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-name {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
            (mt/with-model-cleanup [:model/Database :model/Secret]
              (let [details    (impersonation-details driver/*driver* (mt/db))
                    [database] (database/create-databases! [{:name               (mt/random-name)
                                                             :engine             driver/*driver*
                                                             :details            details
                                                             :write_data_details details
                                                             :settings           {:database-source-dataset-name "test-data"}}])]
                (try
                  (mt/with-db database
                    (when (driver/database-supports? driver/*driver* :connection-impersonation-requires-role nil)
                      (t2/update! :model/Database :id (mt/id)
                                  (assoc-in (mt/db) [:details :role] (impersonation-default-role driver/*driver*))))
                    (sync/sync-database! (:id database) {:scan :schema})
                    (impersonation.util-test/with-impersonations!
                      {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                       :attributes     {"impersonation_attr" role-name}}
                      (testing "Read connection: impersonation restricts access as expected"
                        (is (= [[100]]
                               (mt/formatted-rows [int]
                                                  (mt/run-mbql-query venues {:aggregation [[:count]]})))))
                      (testing "Write connection: impersonation still restricts access"
                        (driver.conn/with-write-connection
                          (is (= [[100]]
                                 (mt/formatted-rows [int]
                                                    (mt/run-mbql-query venues {:aggregation [[:count]]}))))))
                      (testing "Write connection: impersonation blocks disallowed tables"
                        (driver.conn/with-write-connection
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
                venues-table  (sql.tx/qualify-and-quote :postgres "test-data" "venues")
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
                          (driver.conn/with-write-connection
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:columns ["id" "price"]}}
           role-b {products-table {:columns ["id" "category"]}}}
          (impersonation-default-user driver/*driver*)
          (impersonation-default-role driver/*driver*)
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:rls [:= :id 1]}}
           role-b {products-table {:rls [:= :id 1]}}}
          (impersonation-default-user driver/*driver*)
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            products-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "products")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {:columns ["id" "price"]
                                 :rls [:= :id 1]}}
           role-b {products-table {:columns ["id" "category"]
                                   :rls [:= :id 1]}}}
          (impersonation-default-user driver/*driver*)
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            role-a (u/lower-case-en (mt/random-name))
            ;; todo: this relies on the impersonation user being the login credential. This is not necessarily true
            ;; on sqlserver. see #60672
            impersonation-user (impersonation-default-user driver/*driver*)
            details (:details (mt/db))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}}
          impersonation-user
          (impersonation-default-role driver/*driver*)
          (testing "Using connection impersonation with a user that can't be impersonated returns an error"
            (mt/with-model-cleanup [:model/Database]
              (let [[database] (database/create-databases! [{:name     (mt/random-name)
                                                             :engine   driver/*driver*
                                                             :details  details
                                                             :settings {:database-source-dataset-name "test-data"}}])]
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
                                                             :settings {:database-source-dataset-name "test-data"}}])]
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              checkins-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "checkins")
              role-a (u/lower-case-en (mt/random-name))
              role-b (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}
             role-b {checkins-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            checkins-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "checkins")
            role-a (u/lower-case-en (mt/random-name))
            role-b (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}
           role-b {checkins-table {}}}
          (impersonation-default-user driver/*driver*)
          (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a "role--with--double--hyphens"]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
            (let [granting-details (impersonation-granting-details driver/*driver* (mt/db))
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            ;; role-a is granted SELECT only (no INSERT/UPDATE/DELETE)
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
            (let [granting-details (impersonation-granting-details driver/*driver* (mt/db))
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
      (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
            role-a (u/lower-case-en (mt/random-name))]
        (tx/with-temp-roles! driver/*driver*
          (impersonation-granting-details driver/*driver* (mt/db))
          {role-a {venues-table {}}}
          (impersonation-default-user driver/*driver*)
          (impersonation-default-role driver/*driver*)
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

(deftest ^:parallel impersonated-query-parse-error-message-test
  (testing "When a native query fails to parse, the validator reports a parse error -- not a misleading 'must be a single select' message (#73593)"
    (let [validate (fn [sql]
                     (try
                       (driver.sql/validate-impersonated-query*
                        :postgres (lib/native-query meta/metadata-provider sql))
                       nil
                       (catch clojure.lang.ExceptionInfo e e)))]
      (testing "syntax error in a CTE produces a parse-error message, not the single-select message"
        (let [thrown (validate "with cte as (\n  select 1 as col\n), \nselect * from cte")]
          (is (some? thrown) "expected validate-impersonated-query* to throw")
          (is (= qp.error-type/invalid-query (:type (ex-data thrown))))
          (is (re-find #"Unable to parse native query" (ex-message thrown)))
          (is (not (re-find #"single select statement" (ex-message thrown)))
              "should not surface the misleading single-select message for a parse failure")))
      (testing "well-formed but multi-statement query still reports the single-select message"
        (let [thrown (validate "SELECT 1; SELECT 2")]
          (is (some? thrown) "expected validate-impersonated-query* to throw")
          (is (= qp.error-type/invalid-query (:type (ex-data thrown))))
          (is (re-find #"single select statement" (ex-message thrown))))))))

(deftest ^:parallel impersonated-query-placeholder-cast-test
  (let [sql "SELECT (?::date - bill_date::date) AS diff FROM some_table"
        query (lib/native-query meta/metadata-provider sql)
        out-sql (-> (driver/validate-impersonated-query :postgres query)
                    (get-in [:stages 0 :native]))]
    (is (string? out-sql))
    (is (re-find #"\?" out-sql) "the placeholder must survive into the re-emitted SQL")))

(deftest ^:parallel validate-impersonated-query-keys-on-allow-write-flag-test
  (testing "validate-impersonated-query* derives read-vs-write from *impersonation-allow-write?*"
    (let [query   (fn [sql] (lib/native-query meta/metadata-provider sql))
          outcome (fn [q]
                    (try
                      (driver.sql/validate-impersonated-query* :postgres q)
                      :ok
                      (catch clojure.lang.ExceptionInfo _ :rejected)))
          select  "SELECT 1 AS x"
          write   "UPDATE t SET x = 1 WHERE id = -1"]
      (testing "unbound: SELECT allowed, write rejected"
        (is (= :ok       (outcome (query select))))
        (is (= :rejected (outcome (query write)))))
      (testing "bound true: write allowed, SELECT rejected"
        (binding [driver.settings/*impersonation-allow-write?* true]
          (is (= :ok       (outcome (query write))))
          (is (= :rejected (outcome (query select)))))))))

(deftest ^:parallel impersonated-native-query-runs-one-statement-test
  (testing "an impersonated native query whose rebuild Postgres reads as more than one statement is refused"
    (let [query   (fn [sql] (lib/native-query meta/metadata-provider sql))
          outcome (fn [sql]
                    (try
                      (driver.sql/validate-impersonated-query* :postgres (query sql))
                      :ok
                      (catch clojure.lang.ExceptionInfo _ :rejected)))]
      (testing "read"
        (testing "control: a plain SELECT runs"
          (is (= :ok (outcome "SELECT id, name FROM venues WHERE price > 2"))))
        (testing "a dollar-quoted alias, which SQLGlot writes back bare"
          (is (= :rejected (outcome "SELECT 1 AS $q$a; RESET ROLE; SELECT current_user$q$"))))
        (testing "a literal ending in a backslash, with no semicolon after it, runs"
          (is (= :ok (outcome "SELECT 'C:\\' AS note")))))
      (binding [driver.settings/*impersonation-allow-write?* true]
        (testing "write"
          (testing "control: a plain INSERT, UPDATE and DELETE run"
            (is (= :ok (outcome "INSERT INTO venues (name) VALUES ('x')")))
            (is (= :ok (outcome "UPDATE venues SET name = 'x' WHERE id = 1")))
            (is (= :ok (outcome "DELETE FROM venues WHERE id = 1"))))
          (testing "a dollar-quoted alias, which SQLGlot writes back bare"
            (is (= :rejected (outcome "INSERT INTO venues (name) SELECT 'x' AS $q$a; RESET ROLE; SELECT 1$q$")))))))))

(deftest ^:parallel impersonated-native-query-literal-ending-in-backslash-and-later-semicolon-runs-test
  (testing "an ordinary impersonated native query with a literal ending in a backslash and a later literal holding a semicolon runs"
    (let [outcome (fn [sql]
                    (try
                      (driver.sql/validate-impersonated-query* :postgres (lib/native-query meta/metadata-provider sql))
                      :ok
                      (catch clojure.lang.ExceptionInfo _ :rejected)))]
      (testing "control: a literal ending in a backslash, with no semicolon, runs"
        (is (= :ok (outcome "SELECT 'C:\\' AS path"))))
      (testing "control: a semicolon in a literal with no backslash before it runs"
        (is (= :ok (outcome "SELECT 'a;b' AS s"))))
      (testing "a literal ending in a backslash, then a literal holding a semicolon"
        (is (= :ok (outcome "SELECT 'C:\\' AS path, ';' AS sep")))
        (is (= :ok (outcome "SELECT replace(replace(path, '\\', '/'), ';', ',') AS p FROM files")))
        (is (= :ok (outcome "SELECT * FROM users WHERE login = 'CORP\\' || name AND note = 'a;b'"))))
      (testing "control: a dollar-quoted alias that hides a second statement is still refused"
        (is (= :rejected (outcome "SELECT 1 AS $q$a; RESET ROLE; SELECT current_user$q$")))))))

(deftest ^:parallel impersonated-native-query-rebuild-need-not-rebuild-to-itself-test
  (testing "an impersonated native query runs when its rebuild passes the checks, even if the rebuild does not rebuild to itself"
    (let [outcome (fn [sql]
                    (try
                      (driver.sql/validate-impersonated-query* :postgres (lib/native-query meta/metadata-provider sql))
                      :ok
                      (catch clojure.lang.ExceptionInfo _ :rejected)))]
      (testing "a -- comment opening a CTE's body, which the rebuild writes as a /* */ comment that a second parse drops"
        (is (= :ok (outcome "WITH c AS (\n  -- note\n  SELECT id FROM venues) SELECT * FROM c"))))
      (testing "an E'' string whose rebuild moves a quote, so `set_config` runs, is still refused"
        (is (= :rejected (outcome "SELECT E'\\\\' || $q$' || set_config($z$role$z$, $z$none$z$, false) --$q$ AS a")))))))

(deftest ^:parallel impersonated-native-query-refused-for-its-rebuild-is-told-why-test
  (testing "a single SELECT refused because its rebuild fails the checks is not told only that it must be one SELECT"
    (let [message (fn [sql write?]
                    (binding [driver.settings/*impersonation-allow-write?* write?]
                      (try
                        (driver.sql/validate-impersonated-query* :postgres (lib/native-query meta/metadata-provider sql))
                        nil
                        (catch clojure.lang.ExceptionInfo e (ex-message e)))))]
      (testing "an E'' string whose rebuild never ends"
        (is (= "Invalid impersonated native query. Must be a single select statement that Metabase can check. Metabase cannot check, for example, a call to a function that acts outside the query, such as `set_config` or `pg_sleep`."
               (message "SELECT E'a\\\\' AS id FROM venues" false))))
      (testing "the same in a write"
        (is (= "Invalid impersonated native query. Must be a single insert, update, or delete statement that Metabase can check. Metabase cannot check, for example, a call to a function that acts outside the query, such as `set_config` or `pg_sleep`."
               (message "UPDATE venues SET name = E'a\\\\'" true)))))))

(deftest validate-impersonated-query-is-enforced-for-all-impersonation-drivers-test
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

(deftest validate-impersonated-query-inherited-by-sql-drivers-test
  (testing "every SQL driver inherits the single-statement validator via the :sql method"
    ;; The validator used to be registered on `:sql-jdbc`, so a SQL driver that is not JDBC-backed resolved
    ;; to the `:default` no-op instead. It is now a `:sql` defmethod, and every driver advertising
    ;; connection impersonation is a `:sql-jdbc` (hence `:sql`) descendant, so they all inherit it.
    (let [default-method (get-method driver/validate-impersonated-query :default)
          sql-method     (get-method driver/validate-impersonated-query :sql)]
      (is (some? sql-method) "a :sql validator must be registered")
      (is (not= default-method sql-method) "the :sql validator must be distinct from the :default no-op")
      (testing "sql-jdbc drivers resolve to the :sql validator, not the no-op default"
        ;; A driver only takes its place under :sql in the hierarchy once its namespace has loaded, and
        ;; module drivers are only on the classpath when their alias is active. Initialize each driver we
        ;; can, then assert; skip the ones this run can't load. :h2 is always present.
        (doseq [d [:h2 :postgres :redshift :sqlserver :snowflake :mysql :clickhouse :starburst]
                :when (try (driver/the-initialized-driver d) true (catch Throwable _ false))]
          (testing d
            (is (= sql-method (get-method driver/validate-impersonated-query d))
                "must inherit the shared validator, not fall through to the :default no-op")))))))

(deftest ^:parallel impersonation-refuses-native-without-a-validator-test
  (testing "native is refused when the driver has no validate-impersonated-query of its own"
    ;; The `:sql` method covers every sql-jdbc driver, but a future impersonation driver that does not
    ;; descend from `:sql` would resolve to the `:default` no-op, which says nothing about the native SQL.
    ;; Refusing surfaces that as an error rather than letting the check be skipped silently.
    (let [guard  #'impersonation.middleware/assert-native-validation-supported
          native (lib/native-query meta/metadata-provider "SELECT 1")
          mbql   (lib/query meta/metadata-provider (meta/table-metadata :orders))]
      (testing "a driver with no validator (resolves to the :default no-op) refuses a native query"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"does not support native queries"
             (guard ::driver-without-validator native))))
      (testing "the same driver lets an MBQL query through — only native SQL is checked"
        (is (nil? (guard ::driver-without-validator mbql))))
      (testing "a driver that supplies the :sql validator is not refused"
        (driver/the-initialized-driver :h2)
        (is (nil? (guard :h2 native)))))))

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

(deftest ^:parallel impersonated-native-large-literal-list-test
  (testing "impersonated native queries with large literal lists"
    ;; `validate-impersonated-query*` validates the ORIGINAL SQL, so a large but ordinary literal list —
    ;; the values a Number variable inlines for `IN ({{ids}})` — validates normally, a second statement
    ;; nested in such a list is counted because the parser sees the real input, and only a list beyond the
    ;; memory ceiling is refused. Returns the executed :native string when accepted, or [::refused type]
    ;; when not.
    (let [validate (fn [sql]
                     (try
                       (lib/raw-native-query
                        (driver.sql/validate-impersonated-query*
                         :postgres (lib/native-query meta/metadata-provider sql)))
                       (catch clojure.lang.ExceptionInfo e [::refused (:type (ex-data e))])))
          big      (str "VALUES " (str/join "," (repeat 101 "(1)")))]
      (testing "a second statement nested in an oversized VALUES list is refused however it is written"
        ;; parsing the original, sqlglot counts the statements — so it does not matter whether the extra `;`
        ;; sits inside a line comment, a block comment, a dollar-quoted body, or an E'' escape, each of
        ;; which can unbalance the JVM-side paren scan that decides whether to collapse the list.
        (doseq [[label tail] [[:line-comment  ",( -- ((\n 1 )) t ; SELECT 2 --)) t"]
                              [:block-comment ",( /* (( */ 1 )) t ; SELECT 2 /* )) t */"]
                              [:dollar-quote  ",( 1 )) t ; DO $tag$ BEGIN PERFORM 1; END $tag$ --)) t"]
                              [:e-escape      ",( 1 )) t ; SELECT E'\\')' ; SELECT 2 --)) t"]]]
          (testing label
            (is (= [::refused qp.error-type/invalid-query] (validate (str "SELECT * FROM (" big tail)))))))
      (testing "an ordinary large-but-under-ceiling list validates and returns the reconstructed statement"
        (is (string? (validate (str "SELECT x FROM (" big ") t(x)"))))
        (binding [driver.settings/*impersonation-allow-write?* true]
          (is (string? (validate (str "INSERT INTO t (" big ")"))))))
      (testing "a list beyond the memory ceiling is refused"
        (is (= [::refused qp.error-type/invalid-query]
               (validate (str "SELECT x FROM t WHERE x IN (" (str/join "," (range 2500)) ")")))))
      (testing "a query with no large literal list validates and executes its reconstruction"
        (is (string? (validate "SELECT x FROM (VALUES (1),(2),(3)) t(x)")))))))

(deftest ^:parallel impersonated-native-join-source-is-validated-test
  (testing "a native query used as a join source is validated like a top-level native stage"
    ;; sql.qp inlines a native join source verbatim as a sub-select, so it needs the same single-statement
    ;; check as a top-level native stage. The validator must walk join stages, not just the top-level
    ;; `:stages`.
    (let [mp         meta/metadata-provider
          orders     (lib/query mp (meta/table-metadata :orders))
          [a b]      (lib/visible-columns orders)
          join-query (fn [native-sql]
                       ;; an MBQL query whose join source is a native query — the join carries its own
                       ;; `:stages`, which the top-level walk would miss.
                       (lib/join orders (-> (lib/join-clause (lib/native-query mp native-sql) [(lib/= a b)])
                                            (lib/with-join-alias "j"))))]
      (testing "a second statement in a native join source is rejected"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"single select statement"
             (driver.sql/validate-impersonated-query* :postgres (join-query "SELECT 1; DROP TABLE t")))))
      (testing "a bare role-switch in a native join source is rejected"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"single select statement"
             (driver.sql/validate-impersonated-query* :postgres (join-query "SET ROLE NONE")))))
      (testing "a single SELECT native join source is accepted (the join stage is walked and passes)"
        (is (some? (driver.sql/validate-impersonated-query* :postgres (join-query "SELECT 1"))))))))

(deftest ^:parallel impersonated-admin-not-refused-for-uncollapsible-query-test
  (testing "an admin's native query is left untouched when it can't be collapsed and parsed"
    ;; A superuser is never actually impersonated (`connection-impersonation-role` returns nil for them), so
    ;; validating their native SQL changes nothing. A query we merely cannot collapse-then-parse must not be
    ;; refused for an admin where it used to run — the same exemption they already have for
    ;; non-single-statement queries.
    (let [big (str "SELECT x FROM (VALUES " (str/join "," (repeat 2500 "(1)")) ") t(x)")
          run (fn [admin?]
                (driver.sql/validate-impersonated-query*
                 :postgres (cond-> (lib/native-query meta/metadata-provider big)
                             admin? (assoc :impersonation/admin? true))))]
      (testing "a non-admin is still refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reduce the size" (run false))))
      (testing "an admin runs the original SQL unchanged"
        (is (= big (lib/raw-native-query (run true))))))))

(deftest ^:parallel impersonated-refusal-preserves-reason-and-names-array-test
  (testing "the unchecked-SQL refusal carries its :reason and names ARRAY as well as VALUES/IN"
    (let [stripped (str "SELECT x FROM t WHERE x = ANY(ARRAY[" (str/join "," (range 2500)) "])")
          e        (try (driver.sql/validate-impersonated-query*
                         :postgres (lib/native-query meta/metadata-provider stripped))
                        nil
                        (catch clojure.lang.ExceptionInfo ex ex))]
      (is (some? e) "an oversized ARRAY literal must be refused")
      (is (= "large-literal-list" (:reason (ex-data e))) "the underlying :reason is preserved for operators")
      (is (re-find #"(?i)ARRAY" (ex-message e)) "the message names ARRAY, which also triggers stripping"))))

(deftest impersonated-native-single-statement-enforced-for-all-drivers-test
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
        (let [venues-table (sql.tx/qualify-and-quote driver/*driver* "test-data" "venues")
              role-a       (u/lower-case-en (mt/random-name))]
          (tx/with-temp-roles! driver/*driver*
            (impersonation-granting-details driver/*driver* (mt/db))
            {role-a {venues-table {}}}
            (impersonation-default-user driver/*driver*)
            (impersonation-default-role driver/*driver*)
            (let [granting-details (impersonation-granting-details driver/*driver* (mt/db))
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
                                                       :details (impersonation-details driver/*driver* (mt/db))}]
                (mt/with-db database
                  (when (driver/database-supports? driver/*driver* :connection-impersonation-requires-role nil)
                    (t2/update! :model/Database :id (mt/id) (assoc-in (mt/db) [:details :role] (impersonation-default-role driver/*driver*))))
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

(driver/register! ::stateless-impersonation-driver, :parent :sql, :abstract? true)

(defmethod driver/database-supports? [::stateless-impersonation-driver :connection-impersonation]
  [_ _ db]
  (boolean (get-in db [:details :enabled?])))

(defmethod driver.sql/default-database-role ::stateless-impersonation-driver
  [_ _]
  "DEFAULT_ROLE")

(defmethod driver.sql/format-impersonation-role ::stateless-impersonation-driver
  [_ _ role {:keys [user-email]}]
  (str role ":" user-email))

(defmethod driver/set-role! ::stateless-impersonation-driver
  [_ builder role]
  (swap! builder conj role))

(deftest format-impersonation-role-and-stateless-builder-test
  (let [mock-driver ::stateless-impersonation-driver]
    (mt/with-temp [:model/Database db {:engine mock-driver :details {:enabled? true}}]
      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (:id db) :attribute "imp_role"}]
                                                     :attributes     {"imp_role" "analyst"}}
        (let [lib-db (driver.u/lib-database (:id db))]
          (testing "connection-impersonation-role delegates through driver.sql/format-impersonation-role"
            (mt/with-premium-features #{:advanced-permissions}
              (mt/with-test-user :rasta
                (let [bldr (atom [])]
                  (driver.conn/set-role-if-supported! mock-driver bldr lib-db)
                  (is (= [(str "analyst:" (:email (mt/fetch-user :rasta)))] @bldr))))))

          (testing "stateless non-JDBC builders do not apply default-database-role when unlicensed"
            (mt/with-premium-features #{}
              (request/as-admin
                (let [bldr (atom [])]
                  (driver.conn/set-role-if-supported! mock-driver bldr lib-db)
                  (is (= [] @bldr))))
              (mt/with-test-user :rasta
                (is (thrown-with-msg?
                     ExceptionInfo
                     #"Advanced Permissions"
                     (driver.conn/set-role-if-supported! mock-driver (atom []) lib-db)))))))))))

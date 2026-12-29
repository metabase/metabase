(ns metabase-enterprise.impersonation.driver-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.impersonation.driver-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.impersonation.driver-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.db :as impersonation.db]
   [metabase-enterprise.impersonation.driver :as impersonation.driver]
   [metabase-enterprise.impersonation.middleware :as impersonation.middleware]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase-enterprise.test :as met]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.query-processor.error-type :as qp.error-type]
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]))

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
            (is (=? {:access-policy-error? true}
                    (ex-data (is (thrown-with-msg?
                                  clojure.lang.ExceptionInfo
                                  #"Conflicting sandboxing and impersonation policies found."
                                  (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))))))))

(deftest connection-impersonation-role-test-10
  (testing "Rejects a role attribute equal to the driver's default-role sentinel (case-insensitively)"
    (with-redefs [driver.sql/default-database-role (constantly "NONE")]
      (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                     :attributes     {"impersonation_attr" "none"}}
        (is (=? {:access-policy-error? true}
                (ex-data (is (thrown-with-msg?
                              clojure.lang.ExceptionInfo
                              #"Connection impersonation attribute is invalid: role must not be the database default role."
                              (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider)))))))))
      (testing "but a normal role value is still returned unchanged"
        (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "impersonation_attr"}]
                                                       :attributes     {"impersonation_attr" "impersonation_role"}}
          (is (= "impersonation_role"
                 (impersonation.driver/connection-impersonation-role (lib.metadata/database (mt/metadata-provider))))))))))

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

(def impersonation-databases
  "Databases built by [[impersonation-database!]], keyed by `[driver source-database-id]`.

  Emptied by the `:once` fixture below, which deletes whatever ended up in here."
  (atom {}))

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

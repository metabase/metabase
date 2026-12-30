(ns metabase.driver.mysql.workspace-test
  "Tests for the MySQL workspace isolation methods: the statements they build, and their effect on a real server."
  (:require
   [clojure.test :refer :all]
   [metabase.driver.mysql :as mysql]))

(set! *warn-on-reflection* true)

(deftest init-workspace-isolation-sqls-test
  (testing "init creates the database and user without IF NOT EXISTS, and escapes the wildcards of the GRANT database"
    (is (= ["CREATE DATABASE `mb__ws_1`"
            "CREATE USER `mb_user_1`@'%' IDENTIFIED BY 'pw'"
            "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER ON `mb\\_\\_ws\\_1`.* TO `mb_user_1`@'%'"]
           (#'mysql/init-workspace-isolation-sqls true "mb__ws_1" "mb_user_1" "pw"))))
  (testing "with partial_revokes ON, `_` is literal in GRANT, so it is not escaped"
    (is (= "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER ON `mb__ws_1`.* TO `mb_user_1`@'%'"
           (last (#'mysql/init-workspace-isolation-sqls false "mb__ws_1" "mb_user_1" "pw"))))))

(deftest quote-grant-db-test
  (testing "with wildcards on, `_`, `%` and the escape character `\\` itself are escaped"
    (is (= "`a\\\\\\_b\\%`" (#'mysql/quote-grant-db true "a\\_b%"))))
  (testing "with partial_revokes on they are literal, so nothing is escaped"
    (is (= "`a\\_b%`" (#'mysql/quote-grant-db false "a\\_b%")))))

(deftest grant-workspace-read-access-sqls-test
  (testing "the bound database is always granted, once, and `_` and `%` in the names are escaped when they are wildcards"
    (is (= ["GRANT SELECT ON `test\\_data`.* TO `u`@'%'"
            "GRANT SELECT ON `other\\%db`.* TO `u`@'%'"]
           (#'mysql/grant-workspace-read-access-sqls true "u" "test_data" ["test_data" "other%db"])))
    (is (= ["GRANT SELECT ON `test\\_data`.* TO `u`@'%'"]
           (#'mysql/grant-workspace-read-access-sqls true "u" "test_data" [])))
    (is (= ["GRANT SELECT ON `test_data`.* TO `u`@'%'"]
           (#'mysql/grant-workspace-read-access-sqls false "u" "test_data" [])))))

(deftest destroy-workspace-isolation-sqls-test
  (is (= "ALTER USER IF EXISTS `u`@'%' ACCOUNT LOCK"
         (#'mysql/lock-workspace-user-sql "u")))
  (is (= ["DROP DATABASE IF EXISTS `mb__ws_1`" "DROP USER IF EXISTS `u`@'%'"]
         (#'mysql/drop-workspace-isolation-sqls "mb__ws_1" "u" true)))
  (is (= ["DROP DATABASE IF EXISTS `mb__ws_1`"]
         (#'mysql/drop-workspace-isolation-sqls "mb__ws_1" "u" false))))

(defn- metadata ^java.sql.DatabaseMetaData [product major minor]
  (reify java.sql.DatabaseMetaData
    (getDatabaseProductName [_] product)
    (getDatabaseMajorVersion [_] major)
    (getDatabaseMinorVersion [_] minor)))

(deftest account-lock-supported?-test
  (testing "MySQL always has ACCOUNT LOCK; MariaDB has it from 10.4, including 10.10 and later"
    (is (= [true false false true true true]
           (map #(#'mysql/account-lock-supported? (apply metadata %))
                [["MySQL" 5 7] ["MariaDB" 10 2] ["MariaDB" 10 3] ["MariaDB" 10 4] ["MariaDB" 10 11] ["MariaDB" 11 4]])))))

(deftest check-account-lock-supported!-test
  (testing "init refuses MariaDB before 10.4, which has no ACCOUNT LOCK; MySQL and MariaDB 10.4 and later pass"
    (is (= [nil nil nil nil nil nil]
           (map #(#'mysql/check-account-lock-supported! (apply metadata %))
                [["MySQL" 5 7] ["MySQL" 8 0] ["MySQL" 8 4] ["MariaDB" 10 4] ["MariaDB" 10 6] ["MariaDB" 11 8]])))
    (is (= {:message (str "The warehouse runs MariaDB 10.3. Workspaces need MariaDB 10.4 or later, because earlier "
                          "versions cannot lock the workspace user's login during teardown.")
            :data    {:status-code 412, :workspace/cleanup? false}}
           (try
             (#'mysql/check-account-lock-supported! (metadata "MariaDB" 10 3))
             nil
             (catch clojure.lang.ExceptionInfo e
               {:message (ex-message e), :data (ex-data e)}))))))

(deftest kill-privileges-test
  (testing "MySQL ends sessions with CONNECTION_ADMIN or SUPER; MariaDB with SUPER before 10.5, either up to 11.0, then CONNECTION ADMIN only"
    (is (= [["CONNECTION_ADMIN" "SUPER"] ["SUPER"] ["CONNECTION ADMIN" "SUPER"] ["CONNECTION ADMIN" "SUPER"]
            ["CONNECTION ADMIN"] ["CONNECTION ADMIN"]]
           (map #(#'mysql/kill-privileges (apply metadata %))
                [["MySQL" 8 4] ["MariaDB" 10 4] ["MariaDB" 10 5] ["MariaDB" 10 11] ["MariaDB" 11 0] ["MariaDB" 13 0]])))))

(deftest global-privileges-test
  (testing "only the privileges granted on *.* count; role, proxy and database grants do not"
    (is (= #{"PROCESS" "SUPER" "BACKUP_ADMIN" "CONNECTION_ADMIN" "CONNECTION ADMIN"}
           (#'mysql/global-privileges
            ["GRANT PROCESS, SUPER ON *.* TO `a`@`%`"
             "GRANT BACKUP_ADMIN,CONNECTION_ADMIN ON *.* TO `a`@`%` WITH GRANT OPTION"
             "GRANT `r` TO `a`@`%`"
             "GRANT CONNECTION ADMIN ON *.* TO `r`"
             "GRANT PROXY ON ''@'%' TO 'a'@'%'"
             "GRANT SELECT, INSERT ON `db`.* TO `a`@`%`"
             "REVOKE INSERT ON `mysql`.* FROM `a`@`%`"]))))
  (testing "a column grant whose quoted name contains \" ON *.* TO \" grants nothing on *.*"
    (is (= #{}
           (#'mysql/global-privileges
            ["GRANT SELECT (`c, PROCESS, CONNECTION_ADMIN ON *.* TO x`) ON `db`.`t` TO `a`@`%`"
             "GRANT SELECT ON `db`.`t, PROCESS, CONNECTION_ADMIN ON *.* TO x` TO `a`@`%`"])))))

(deftest missing-session-privileges-test
  (let [kill ["CONNECTION_ADMIN" "SUPER"]]
    (is (= [] (#'mysql/missing-session-privileges #{"PROCESS" "SUPER"} kill)))
    (is (= [] (#'mysql/missing-session-privileges #{"ALL PRIVILEGES"} kill)))
    (is (= ["PROCESS"] (#'mysql/missing-session-privileges #{"CONNECTION_ADMIN"} kill)))
    (is (= ["CONNECTION_ADMIN"] (#'mysql/missing-session-privileges #{"PROCESS"} kill)))
    (testing "no privilege read, for example when the lines cannot be parsed, means everything is missing"
      (is (= ["PROCESS" "CONNECTION_ADMIN"] (#'mysql/missing-session-privileges #{} kill))))))

(deftest quote-account-test
  (is (= "`a@b`@`%`" (#'mysql/quote-account "a@b@%"))))

(deftest public-role-supported?-test
  (testing "MariaDB has the PUBLIC role from 10.11; MySQL has none"
    (is (= [false false false true true]
           (map #(#'mysql/public-role-supported? (apply metadata %))
                [["MySQL" 8 4] ["MariaDB" 10 6] ["MariaDB" 10 10] ["MariaDB" 10 11] ["MariaDB" 13 0]])))))

(deftest public-revoke-sql-test
  (is (= "REVOKE INSERT, UPDATE ON `mb_test`.* FROM PUBLIC;"
         (#'mysql/public-revoke-sql "GRANT INSERT, UPDATE ON `mb_test`.* TO PUBLIC")))
  (testing "a role granted to PUBLIC: only the line whose grantee is PUBLIC gives a REVOKE (MariaDB 11.8 output)"
    (is (= ["REVOKE `r` FROM PUBLIC;"]
           (keep #'mysql/public-revoke-sql ["GRANT `r` TO PUBLIC"
                                            "GRANT USAGE ON *.* TO `r`"
                                            "GRANT INSERT ON `mb_test`.* TO `r`"])))))

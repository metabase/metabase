(ns metabase.app-db.spec-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.spec :as mdb.spec]
   [metabase.config.core :as config]))

(defn- default-pg-spec [db]
  {:classname                     "org.postgresql.Driver"
   :subprotocol                   "postgresql"
   :subname                       (format "//localhost:5432/%s" db)
   :OpenSourceSubProtocolOverride true
   :ApplicationName               config/mb-version-and-process-identifier})

(deftest basic-test
  (testing "Basic minimal config"
    (is (= (default-pg-spec "metabase")
           (mdb.spec/spec
            :postgres
            {:host "localhost"
             :port 5432
             :db   "metabase"})))))

(deftest defaults-test
  (testing (str "Users that don't specify a `:dbname` (and thus no `:db`) will use the user's default, we should "
                "allow that")
    (is (= (assoc (default-pg-spec "") :dbname nil)
           (mdb.spec/spec
            :postgres
            {:host   "localhost"
             :port   5432
             :dbname nil
             :db     nil})))))

(deftest allow-other-nils-test
  (testing "We should be tolerant of other random nil values sneaking through"
    (is (= (assoc (default-pg-spec "") :dbname nil, :somethingrandom nil)
           (mdb.spec/spec
            :postgres
            {:host            "localhost"
             :port            nil
             :dbname          nil
             :db              nil
             :somethingrandom nil})))))

(deftest postgres-default-values-test
  (testing "Not specifying any of the values results in defaults"
    (is (= (default-pg-spec "")
           (mdb.spec/spec :postgres {})))))

(defn- default-mysql-spec [db]
  {:classname                     "org.mariadb.jdbc.Driver"
   :subprotocol                   "mysql"
   :subname                       (str "//localhost:3306/" db
                                       "?permitMysqlScheme=true&nullCatalogMeansCurrent=true"
                                       "&readOnlyPropagatesToServer=false")})

(deftest mysql-default-port-test
  (testing "Check that we default to port 3306 for MySQL databases, if `:port` is `nil`"
    (is (= (assoc (default-mysql-spec "") :dbname nil)
           (mdb.spec/spec
            :mysql
            {:host   "localhost"
             :port   nil
             :dbname nil
             :db     nil})))))

(deftest ^:parallel add-mysql-url-options-test
  (testing "an option that is already in the URL wins"
    (is (= "jdbc:mysql://localhost/db?permitMysqlScheme&readOnlyPropagatesToServer=true&nullCatalogMeansCurrent=true"
           (mdb.spec/add-mysql-url-options
            "jdbc:mysql://localhost/db?permitMysqlScheme&readOnlyPropagatesToServer=true"))))
  (testing "a database named like an option does not count as the option"
    (is (= (str "//localhost/permitMysqlScheme?permitMysqlScheme=true&nullCatalogMeansCurrent=true"
                "&readOnlyPropagatesToServer=false")
           (mdb.spec/add-mysql-url-options "//localhost/permitMysqlScheme"))))
  (testing "the client's other name for an option counts as the option"
    (is (= "//localhost/db?nullDatabaseMeansCurrent=false&permitMysqlScheme=true&readOnlyPropagatesToServer=false"
           (mdb.spec/add-mysql-url-options "//localhost/db?nullDatabaseMeansCurrent=false"))))
  (testing "the client only accepts permitMysqlScheme in this case"
    (is (str/includes? (mdb.spec/add-mysql-url-options "//localhost/db?PERMITMYSQLSCHEME=true")
                       "&permitMysqlScheme=true"))))

(deftest ^:parallel add-mysql-app-db-url-options-test
  (testing "the app DB's connections get the collation of its tables, unless the URL has one"
    (is (= (str (mdb.spec/add-mysql-url-options "//localhost/db") "&connectionCollation=utf8mb4_unicode_ci")
           (mdb.spec/add-mysql-app-db-url-options "//localhost/db")))
    (is (= (mdb.spec/add-mysql-url-options "//localhost/db?connectionCollation=utf8mb4_bin")
           (mdb.spec/add-mysql-app-db-url-options "//localhost/db?connectionCollation=utf8mb4_bin")))))

(deftest ^:parallel update-mysql-url-options-test
  (are [expected url] (= (mdb.spec/add-mysql-app-db-url-options expected)
                         (mdb.spec/update-mysql-url-options url))
    "jdbc:mysql://h/db"               "jdbc:mysql://h/db"
    "jdbc:mysql://h/db?useSSL=true"   "jdbc:mysql://h/db?useSSL=true"
    ;; 3.x refuses this value, which 2.x ignored
    "jdbc:mysql://h/db"               "jdbc:mysql://h/db?sslMode=PREFERRED"
    "jdbc:mysql://h/db"               "jdbc:mysql://h/db?sslMode=require"
    "jdbc:mysql://h/db?a=1&b=2"       "jdbc:mysql://h/db?a=1&sslmode=preferred&b=2"
    "jdbc:mysql://h/db?sslMode=trust" "jdbc:mysql://h/db?sslMode=trust"))

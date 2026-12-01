(ns ^:mb/driver-tests metabase-enterprise.workspaces.clickhouse-revoke-test
  "ClickHouse tests for [[driver/revoke-workspace-read-access!]] with materialized views that the workspace user
  creates in its output database. ClickHouse runs a materialized view inside every INSERT into the view's source
  table, so a revoke must neither leave such a view copying the removed schema's rows nor break those INSERTs."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(defn- do-with-clickhouse-workspace!
  "Creates one input database per key of `inputs`, each with tables `t` and `u` (`id Int32, v String`) holding the
  row `(1, <key>)`, then a workspace that reads all of them. Calls `f` with `:admin` and `:user` (JDBC specs),
  `:out` (the output database), `:db` (input database names by key) and `:revoke!` (revokes the given keys).
  Drops everything it created."
  [inputs f]
  (let [database  (mt/db)
        details   (:details database)
        admin     (sql-jdbc.conn/connection-details->spec :clickhouse details)
        run-id    (subs (str (random-uuid)) 0 8)
        db        (into {} (for [k inputs] [k (str "mb_in_" (name k) "_t3_" run-id)]))
        workspace (let [ws {:id (Long/parseLong run-id 16) :name (str "ch-revoke-t3-" run-id)}]
                    (merge ws (driver/workspace-isolation-details :clickhouse database ws)))
        user      (sql-jdbc.conn/connection-details->spec :clickhouse (merge details (:database_details workspace)))]
    (try
      (doseq [[k d] db]
        (jdbc/execute! admin [(str "CREATE DATABASE `" d "`")])
        (doseq [t ["t" "u"]]
          (jdbc/execute! admin [(format "CREATE TABLE `%s`.`%s` (id Int32, v String) ENGINE = MergeTree ORDER BY id" d t)])
          (jdbc/execute! admin [(format "INSERT INTO `%s`.`%s` VALUES (1, '%s')" d t (name k))])))
      (driver/init-workspace-isolation! :clickhouse database workspace)
      (driver/grant-workspace-read-access! :clickhouse database workspace (vals db))
      (f {:admin   admin
          :user    user
          :out     (:schema workspace)
          :db      db
          :revoke! #(driver/revoke-workspace-read-access! :clickhouse database workspace (map db %))})
      (finally
        (try (driver/destroy-workspace-isolation! :clickhouse database workspace) (catch Throwable _))
        (doseq [d (vals db)]
          (try (jdbc/execute! admin [(str "DROP DATABASE IF EXISTS `" d "`")]) (catch Throwable _)))))))

(defn- revoke-outcome
  "Calls `revoke!` on `ks`. Returns `:revoked`, or the `ex-data` of the ex-info it threw."
  [revoke! ks]
  (try
    (revoke! ks)
    :revoked
    (catch clojure.lang.ExceptionInfo e
      (ex-data e))))

(defn- insert-error
  "Runs `sql` as `spec`. Returns nil, or the message of the exception it threw."
  [spec sql]
  (try
    (jdbc/execute! spec [sql])
    nil
    (catch Throwable t
      (ex-message t))))

(defn- denied?
  [spec sql]
  (try
    (jdbc/query spec [sql])
    false
    (catch java.sql.SQLException _
      true)))

(defn- copy-after-revoke!
  "In a workspace reading `:a` and `:b`, the workspace user creates `out.copy`, and the view `mv-sql` when given
  (formatted with out, out, `a`.t, `b`.t). Then B is revoked, and the admin inserts `b-after-revoke` into `b`.t and a
  row into `a`.t. Returns `{:revoke <revoke-outcome> :copy <set of v the user reads from out.copy>}`, with
  preconditions asserted on the way."
  [mv-sql]
  (do-with-clickhouse-workspace!
   [:a :b]
   (fn [{:keys [admin user out db revoke!]}]
     (let [a-t (format "`%s`.t" (:a db))
           b-t (format "`%s`.t" (:b db))]
       (jdbc/execute! user [(format "CREATE TABLE `%s`.copy (id Int32, v String) ENGINE = MergeTree ORDER BY id" out)])
       (when mv-sql
         (jdbc/execute! user [(format mv-sql out out a-t b-t)]))
       (testing "precondition: before the revoke the workspace user reads B"
         (is (= [{:v "b"}] (jdbc/query user [(str "SELECT v FROM " b-t)]))))
       (let [outcome (revoke-outcome revoke! [:b])]
         (when (= :revoked outcome)
           (testing "precondition: after the revoke a direct read of B is denied"
             (is (denied? user (str "SELECT v FROM " b-t)))))
         (jdbc/execute! admin [(str "INSERT INTO " b-t " VALUES (2, 'b-after-revoke')")])
         (jdbc/execute! admin [(str "INSERT INTO " a-t " VALUES (2, 'a-after-revoke')")])
         {:revoke outcome
          :copy   (set (map :v (jdbc/query user [(format "SELECT v FROM `%s`.copy" out)])))})))))

(deftest ^:synchronized revoke-cuts-off-join-materialized-view-test
  (mt/test-driver :clickhouse
    (testing "control: with no materialized view, nothing of B reaches the output after the revoke"
      (let [{:keys [revoke copy]} (copy-after-revoke! nil)]
        (is (= :revoked revoke))
        (is (= #{} copy))))
    (testing "a materialized view that joins B is refused, or copies no row inserted into B after the revoke"
      (let [{:keys [revoke copy]} (copy-after-revoke!
                                   (str "CREATE MATERIALIZED VIEW `%s`.mv TO `%s`.copy AS "
                                        "SELECT b.id AS id, b.v AS v FROM %s AS a CROSS JOIN %s AS b"))]
        (if (= :revoked revoke)
          (is (not (contains? copy "b-after-revoke"))
              (str "the workspace user reads from out.copy: " (pr-str copy)))
          (is (integer? (:status-code revoke))))))))

(deftest ^:synchronized revoke-refuses-definer-join-view-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :c]
     (fn [{:keys [admin user out db revoke!]}]
       (let [a-t (format "`%s`.t" (:a db))
             c-u (format "`%s`.u" (:c db))
             definer-view (fn [view select]
                            (jdbc/execute! user [(format (str "CREATE MATERIALIZED VIEW `%s`.%s ENGINE = MergeTree "
                                                              "ORDER BY id DEFINER = CURRENT_USER SQL SECURITY DEFINER "
                                                              "AS %s")
                                                         out view select)]))]
         (testing "control: a definer view whose source table is in C is refused with 409"
           (definer-view "mv_on_c" (str "SELECT id FROM " c-u))
           (is (= 409 (:status-code (revoke-outcome revoke! [:c]))))
           (jdbc/execute! admin [(format "DROP TABLE `%s`.mv_on_c SYNC" out)]))
         (testing "a definer view on A that joins C"
           (definer-view "mv_join" (str "SELECT t.id AS id FROM " a-t " AS t INNER JOIN " c-u " AS u ON t.id = u.id"))
           (testing "precondition: an INSERT into A succeeds before the revoke"
             (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (2, 'a-before')")))))
           (let [outcome (revoke-outcome revoke! [:c])]
             (testing "is refused with 409, or INSERTs into A still succeed after the revoke"
               (if (= :revoked outcome)
                 (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (3, 'a-after')"))))
                 (is (= 409 (:status-code outcome))))))))))))

(defn- revoke-names!
  "Calls [[driver/revoke-workspace-read-access!]] with `names` as given, for the workspace whose user connects with
  `user` and whose output database is `out`."
  [user out names]
  (driver/revoke-workspace-read-access! :clickhouse (mt/db) {:schema out :database_details {:user (:user user)}} names))

(deftest ^:synchronized revoke-of-star-name-leaves-other-schemas-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a]
     (fn [{:keys [user out db]}]
       (let [a-t      (format "SELECT v FROM `%s`.t" (:a db))
             own-t    (format "SELECT v FROM `%s`.own" out)
             readable (fn [] {:a (not (denied? user a-t)) :own (not (denied? user own-t))})]
         (jdbc/execute! user [(format "CREATE TABLE `%s`.own (id Int32, v String) ENGINE = MergeTree ORDER BY id" out)])
         (jdbc/execute! user [(format "INSERT INTO `%s`.own VALUES (1, 'own')" out)])
         (testing "precondition: the workspace user reads A and its own output table"
           (is (= {:a true :own true} (readable))))
         (testing "control: a revoke of a name that matches no database leaves A and the output readable"
           (revoke-names! user out [(str "no_such_db_t4_" (subs (str (random-uuid)) 0 8))])
           (is (= {:a true :own true} (readable))))
         (testing "a revoke of the name `*` leaves A and the output readable"
           (revoke-names! user out ["*"])
           (is (= {:a true :own true} (readable)))))))))

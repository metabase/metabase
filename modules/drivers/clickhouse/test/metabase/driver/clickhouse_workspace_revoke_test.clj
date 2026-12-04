(ns ^:mb/driver-tests metabase.driver.clickhouse-workspace-revoke-test
  "ClickHouse tests for [[driver/revoke-workspace-read-access!]] with materialized views that the workspace user
  creates in its output database. ClickHouse runs a materialized view inside every INSERT into the view's source
  table, so a revoke must neither leave such a view copying the removed schema's rows nor break those INSERTs."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.clickhouse :as clickhouse]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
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
          (is (= 409 (:status-code revoke))))))))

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

;;; The check after the REVOKE, which grants SELECT back when a view appeared during the revoke.

(defn- create-definer-view!
  "As the workspace user `user`, creates the definer materialized view `<out>.mv` on `source` (a qualified table)."
  [user out source]
  (jdbc/execute! user [(format (str "CREATE MATERIALIZED VIEW `%s`.mv ENGINE = MergeTree ORDER BY id "
                                    "DEFINER = CURRENT_USER SQL SECURITY DEFINER AS SELECT id FROM %s")
                               out source)]))

(defn- with-view-made-after-first-check!
  "Calls `thunk` with the first view check of the ClickHouse revoke returning no view, as when the workspace user
  creates the view after that check and before the REVOKE. Later checks run as written."
  [thunk]
  (let [checks (atom 0)
        real   @#'clickhouse/output-materialized-views]
    (with-redefs-fn {#'clickhouse/output-materialized-views
                     (fn [& args] (if (= 1 (swap! checks inc)) [] (apply real args)))}
      thunk)))

(defn- outcome
  "Calls `thunk`. Returns `:returned`, or `{:status-code :message :class}` of what it threw."
  [thunk]
  (try
    (thunk)
    :returned
    (catch Throwable t
      {:status-code (:status-code (ex-data t)) :message (ex-message t) :class (.getName (class t))})))

(deftest ^:synchronized revoke-grant-back-grants-only-what-the-user-read-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :b :s]
     (fn [{:keys [admin user out db revoke!]}]
       (let [read-of (fn [k] (format "SELECT v FROM `%s`.t" (db k)))
             a-t     (format "`%s`.t" (:a db))]
         (revoke! [:s])
         (testing "precondition: after a plain revoke of S, the workspace user cannot read S"
           (is (denied? user (read-of :s))))
         (create-definer-view! user out a-t)
         (testing "a view on A made between the check and the REVOKE, in a remove of A and S"
           (let [result (with-view-made-after-first-check! #(outcome (fn [] (revoke! [:a :s]))))]
             (testing "control: the revoke refuses with 409, A is readable again and INSERTs into A succeed"
               (is (= 409 (:status-code result)))
               (is (not (denied? user (read-of :a))))
               (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (5, 'a5')")))))
             (testing "the refused revoke leaves the user without read access to S, which it did not hold before"
               (is (denied? user (read-of :s))))))
         (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:s db) (:user user))])
         (testing "the same race with the name `*` in the remove leaves S unreadable"
           (let [result (with-view-made-after-first-check!
                          #(outcome (fn [] (driver/revoke-workspace-read-access!
                                            :clickhouse (mt/db) {:schema out :database_details {:user (:user user)}}
                                            [(:a db) "*"]))))]
             (is (= 409 (:status-code result)))
             (is (denied? user (read-of :s))))))))))

(defn- proxy-of
  "A proxy of `iface` over `target`: calls `handle` with the method name and args first; when it returns ::delegate,
  calls the method on `target`."
  [^Class iface target handle]
  (java.lang.reflect.Proxy/newProxyInstance
   (.getContextClassLoader (Thread/currentThread))
   (into-array Class [iface])
   (reify java.lang.reflect.InvocationHandler
     (invoke [_ _ method args]
       (let [r (handle (.getName ^java.lang.reflect.Method method) (vec args))]
         (if (= ::delegate r)
           (try
             (.invoke ^java.lang.reflect.Method method target args)
             (catch java.lang.reflect.InvocationTargetException e
               (throw (ex-cause e))))
           r))))))

(defn- with-grant-failing!
  "Calls `thunk` with each SQL statement of the ClickHouse driver that starts with GRANT throwing a SQLException when
  `(fail? n)` is true, `n` counting those statements from 1."
  [fail? thunk]
  (let [real   sql-jdbc.execute/do-with-connection-with-options
        grants (atom 0)
        stmt   (fn [s] (proxy-of java.sql.Statement s
                                 (fn [m [sql]]
                                   (if (and (= "execute" m) (string? sql) (str/starts-with? sql "GRANT")
                                            (fail? (swap! grants inc)))
                                     (throw (java.sql.SQLException. "grant failed (injected)"))
                                     ::delegate))))
        conn (fn [c] (proxy-of java.sql.Connection c
                               (fn [m _] (if (= "createStatement" m)
                                           (stmt (.createStatement ^java.sql.Connection c))
                                           ::delegate))))]
    (with-redefs [sql-jdbc.execute/do-with-connection-with-options
                  (fn [driver db opts f] (real driver db opts (fn [c] (f (conn c)))))]
      (thunk))))

(deftest ^:synchronized revoke-grant-back-failure-names-the-views-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :b]
     (fn [{:keys [admin user out db revoke!]}]
       (let [a-t (format "`%s`.t" (:a db))]
         (create-definer-view! user out a-t)
         (let [result (with-grant-failing! (constantly true) #(with-view-made-after-first-check! (fn [] (outcome (fn [] (revoke! [:a]))))))]
           (testing "precondition: the injected failure reached the grant-back, which answers 500"
             (is (= 500 (:status-code result))))
           (testing "when the grant-back fails, the error names the view that now breaks INSERTs into A"
             (is (str/includes? (str (:message result)) "`mv`")
                 (pr-str result)))
           (testing "characterization: A stays revoked and INSERTs into A fail"
             (is (denied? user (format "SELECT v FROM %s" a-t)))
             (is (some? (insert-error admin (str "INSERT INTO " a-t " VALUES (6, 'a6')")))))))))))

(deftest ^:synchronized revoke-grant-back-restores-table-and-global-grants-test
  (mt/test-driver :clickhouse
    (testing "a table-level SELECT in a removed database is granted back after the race 409"
      (do-with-clickhouse-workspace!
       [:a :s]
       (fn [{:keys [admin user out db revoke!]}]
         (let [a-t (format "`%s`.t" (:a db))
               s-t (format "`%s`.t" (:s db))]
           ;; the user reads S through a table-level grant only
           (revoke! [:s])
           (jdbc/execute! admin [(format "GRANT SELECT ON %s TO `%s`" s-t (:user user))])
           (is (not (denied? user (str "SELECT v FROM " s-t))) "premise: the user reads S.t")
           (create-definer-view! user out a-t)
           (let [result (with-view-made-after-first-check! #(outcome (fn [] (revoke! [:a :s]))))]
             (is (= 409 (:status-code result)))
             (is (not (denied? user (str "SELECT v FROM " a-t))))
             (is (not (denied? user (str "SELECT v FROM " s-t))) "the table-level grant is back"))))))
    (testing "with SELECT on every database, the race 409 leaves the removed database readable and INSERTs working"
      (do-with-clickhouse-workspace!
       [:a]
       (fn [{:keys [admin user out db revoke!]}]
         (let [a-t (format "`%s`.t" (:a db))]
           ;; the user reads A through SELECT on every database only
           (revoke! [:a])
           (jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
           (is (not (denied? user (str "SELECT v FROM " a-t))) "premise: the user reads A")
           (create-definer-view! user out a-t)
           (let [result (with-view-made-after-first-check! #(outcome (fn [] (revoke! [:a]))))]
             (is (= 409 (:status-code result)))
             (is (not (denied? user (str "SELECT v FROM " a-t))))
             (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (7, 'a7')")))))))))))

(deftest ^:synchronized revoke-grant-back-failing-part-way-names-only-what-it-did-not-restore-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :b]
     (fn [{:keys [user out db revoke!]}]
       (create-definer-view! user out (format "`%s`.t" (:a db)))
       (let [result (with-grant-failing! #(= 2 %)
                      #(with-view-made-after-first-check! (fn [] (outcome (fn [] (revoke! [:a :b]))))))]
         (testing "the first grant-back succeeded, the second failed"
           (is (not (denied? user (format "SELECT v FROM `%s`.t" (:a db)))))
           (is (denied? user (format "SELECT v FROM `%s`.t" (:b db)))))
         (testing "the error names only what it did not grant back"
           (is (= 500 (:status-code result)))
           (is (str/includes? (:message result) (str "`" (:b db) "`")))
           (is (not (str/includes? (:message result) (str "`" (:a db) "`"))))))))))

;;; What the workspace user holds after the race 409, by the kind of grant it held before the request.

(defn- race-409!
  "The workspace user makes a definer view on A.t; then `ks` are revoked with the first view check missing the view.
  Asserts that the revoke refuses with 409 and that A is readable again."
  [{:keys [user out db revoke!]} ks]
  (create-definer-view! user out (format "`%s`.t" (:a db)))
  (let [result (with-view-made-after-first-check! #(outcome (fn [] (revoke! ks))))]
    (testing "the revoke refuses with 409 and A is readable again"
      (is (= 409 (:status-code result)))
      (is (not (denied? user (format "SELECT v FROM `%s`.t" (:a db))))))))

(deftest ^:synchronized revoke-grant-back-replays-partial-revokes-test
  (mt/test-driver :clickhouse
    (testing "SELECT on S with one table of S revoked: after the race 409 that table is still denied"
      (do-with-clickhouse-workspace!
       [:a :s]
       (fn [{:keys [admin user db] :as ctx}]
         (let [s-t (format "`%s`.t" (:s db))
               s-u (format "`%s`.u" (:s db))]
           (jdbc/execute! admin [(format "REVOKE SELECT ON %s FROM `%s`" s-u (:user user))])
           (testing "precondition: the user reads S.t and is denied S.u"
             (is (not (denied? user (str "SELECT v FROM " s-t))))
             (is (denied? user (str "SELECT v FROM " s-u))))
           (race-409! ctx [:a :s])
           (is (not (denied? user (str "SELECT v FROM " s-t))) "S.t is readable again")
           (is (denied? user (str "SELECT v FROM " s-u)) "S.u, which the user could not read before, is denied")))))
    (testing "SELECT on every database with S revoked: after the race 409 S is still denied"
      (do-with-clickhouse-workspace!
       [:a :s]
       (fn [{:keys [admin user db] :as ctx}]
         (let [s-t (format "`%s`.t" (:s db))]
           (doseq [k [:a :s]]
             (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (db k) (:user user))]))
           (jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
           (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:s db) (:user user))])
           (testing "precondition: the user is denied S"
             (is (denied? user (str "SELECT v FROM " s-t))))
           (race-409! ctx [:a :s])
           (is (denied? user (str "SELECT v FROM " s-t)) "S, which the user could not read before, is denied")))))))

(deftest ^:synchronized revoke-grant-back-restores-grant-option-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :s]
     (fn [{:keys [admin user db] :as ctx}]
       (let [grant-option (fn [] (mapv :grant_option
                                       (jdbc/query admin [(str "SELECT grant_option FROM system.grants WHERE user_name = ? "
                                                               "AND access_type = 'SELECT' AND database = ?")
                                                          (:user user) (:s db)])))]
         (jdbc/execute! admin [(format "GRANT SELECT ON `%s`.* TO `%s` WITH GRANT OPTION" (:s db) (:user user))])
         (testing "precondition: the user holds SELECT on S with the grant option"
           (is (= [1] (grant-option))))
         (race-409! ctx [:a :s])
         (is (= [1] (grant-option)) "the grant on S still carries the grant option"))))))

(deftest ^:synchronized revoke-grant-back-restores-read-through-wildcard-grant-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a]
     (fn [{:keys [admin user out db revoke!]}]
       (let [a-t (format "`%s`.t" (:a db))]
         ;; the user reads A through a wildcard grant only
         (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:a db) (:user user))])
         (jdbc/execute! admin [(format "GRANT SELECT ON mb_in_a*.* TO `%s`" (:user user))])
         (testing "precondition: the user reads A, and an INSERT into A succeeds"
           (is (not (denied? user (str "SELECT v FROM " a-t))))
           (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (2, 'a2')")))))
         (create-definer-view! user out a-t)
         (let [result (with-view-made-after-first-check! #(outcome (fn [] (revoke! [:a]))))]
           (is (= 409 (:status-code result)))
           (is (not (denied? user (str "SELECT v FROM " a-t))) "A is readable again")
           (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (3, 'a3')")))
               "an INSERT into A, the definer view's source table, succeeds")))))))

(deftest ^:synchronized revoke-grant-back-of-table-named-star-grants-no-other-table-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :s]
     (fn [{:keys [admin user db] :as ctx}]
       (let [s-t (format "SELECT v FROM `%s`.t" (:s db))]
         (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:s db) (:user user))])
         (jdbc/execute! admin [(format "CREATE TABLE `%s`.`*` (id Int32, v String) ENGINE = MergeTree ORDER BY id" (:s db))])
         (jdbc/execute! admin [(format "GRANT SELECT ON `%s`.`*` TO `%s`" (:s db) (:user user))])
         (testing "precondition: the user holds SELECT on the table `*` of S only, and cannot read S.t"
           (is (= [{:table "*"}]
                  (jdbc/query admin [(str "SELECT table FROM system.grants WHERE user_name = ? AND access_type = 'SELECT' "
                                          "AND database = ? AND is_partial_revoke = 0")
                                     (:user user) (:s db)])))
           (is (denied? user s-t)))
         (race-409! ctx [:a :s])
         (is (denied? user s-t) "after the race 409 the user still cannot read S.t")
         (is (not (denied? user (format "SELECT v FROM `%s`.`*`" (:s db)))) "the grant on the table `*` is back"))))))

(deftest ^:synchronized revoke-takes-dictget-on-removed-database-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :s]
     (fn [{:keys [admin user db revoke!]}]
       (let [s         (:s db)
             dict-read (format "SELECT dictGet('%s.d', 'v', toUInt64(1)) AS v" s)]
         (jdbc/execute! admin [(format "CREATE TABLE `%s`.src (id UInt64, v String) ENGINE = MergeTree ORDER BY id" s)])
         (jdbc/execute! admin [(format "INSERT INTO `%s`.src VALUES (1, 's-secret')" s)])
         (jdbc/execute! admin [(format (str "CREATE DICTIONARY `%s`.d (id UInt64, v String) PRIMARY KEY id "
                                            "SOURCE(CLICKHOUSE(DB '%s' TABLE 'src')) LAYOUT(FLAT()) LIFETIME(0)")
                                       s s)])
         (testing "control: the workspace user, never granted dictGet, is refused the dictGet call"
           (is (denied? user dict-read)))
         (jdbc/execute! admin [(format "GRANT dictGet ON `%s`.* TO `%s`" s (:user user))])
         (testing "precondition: with the grant, the workspace user reads S through dictGet"
           (is (= [{:v "s-secret"}] (jdbc/query user [dict-read]))))
         (is (= :returned (outcome #(revoke! [:s]))))
         (is (denied? user dict-read) "after the remove of S the dictGet call is refused"))))))

(deftest ^:synchronized revoke-through-wildcard-grant-on-exact-name-returns-test
  (mt/test-driver :clickhouse
    (testing "control: with a database-level grant, the remove returns and the user cannot read A"
      (do-with-clickhouse-workspace!
       [:a]
       (fn [{:keys [user db revoke!]}]
         (let [a-t (format "SELECT v FROM `%s`.t" (:a db))]
           (is (= :returned (outcome #(revoke! [:a]))))
           (is (denied? user a-t))))))
    (testing "with SELECT on `<A>*.*` only, the remove and a repeat of it each return, and the user cannot read A"
      (do-with-clickhouse-workspace!
       [:a]
       (fn [{:keys [admin user db revoke!]}]
         (let [a-t (format "SELECT v FROM `%s`.t" (:a db))]
           (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:a db) (:user user))])
           (jdbc/execute! admin [(format "GRANT SELECT ON %s*.* TO `%s`" (:a db) (:user user))])
           (testing "precondition: the user reads A through the wildcard grant"
             (is (not (denied? user a-t))))
           (doseq [attempt [:first :repeat]]
             (testing (str (name attempt) " remove")
               (is (= :returned (outcome #(revoke! [:a]))))
               (is (denied? user a-t))))))))))

(deftest ^:synchronized materialized-views-409-message-holds-no-control-character-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a]
     (fn [{:keys [admin user out db revoke!]}]
       (let [a-t     (format "`%s`.t" (:a db))
             view!   (fn [view-name]
                       (jdbc/execute! user [(format (str "CREATE MATERIALIZED VIEW `%s`.`%s` ENGINE = MergeTree "
                                                         "ORDER BY id AS SELECT id FROM %s")
                                                    out view-name a-t)]))
             drop!   (fn [view-name]
                       (jdbc/execute! admin [(format "DROP TABLE `%s`.`%s` SYNC" out view-name)]))
             refusal (fn [] (outcome #(revoke! [:a])))]
         (testing "control: a 409 for a view with an ordinary name lists that name"
           (view! "mv_plain")
           (is (=? {:status-code 409 :message #(str/includes? % "`mv_plain`")} (refusal)))
           (drop! "mv_plain"))
         (testing "a view whose name holds a line break is listed with the line break escaped"
           (view! "mv\nnext")
           (let [{:keys [status-code message]} (refusal)]
             (is (= 409 status-code))
             (is (not (re-find #"\p{Cntrl}" message)) (pr-str message))
             (is (str/includes? message "`mv\\u000anext`")))
           (drop! "mv\nnext")))))))

(defn- with-grant-made-after-revoke!
  "Calls `thunk` with `grant!` run where the ClickHouse revoke's second view check runs, after its REVOKE and before
  its read-back, as when an administrator grants during the revoke. No view check finds a view."
  [grant! thunk]
  (let [checks (atom 0)]
    (with-redefs-fn {#'clickhouse/output-materialized-views
                     (fn [& _] (when (= 2 (swap! checks inc)) (grant!)) [])}
      thunk)))

(deftest ^:synchronized revoke-refuses-when-a-grant-on-the-database-remains-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a]
     (fn [{:keys [admin user db revoke!]}]
       (let [a-t    (format "SELECT v FROM `%s`.t" (:a db))
             grant! #(jdbc/execute! admin [(format "GRANT SELECT ON `%s`.* TO `%s`" (:a db) (:user user))])]
         (testing "control: with no grant made during the revoke, the remove returns"
           (is (= :returned (with-grant-made-after-revoke! (constantly nil) #(outcome (fn [] (revoke! [:a])))))))
         (grant!)
         (testing "a grant on the database made during the revoke"
           (let [result (with-grant-made-after-revoke! grant! #(outcome (fn [] (revoke! [:a]))))]
             (testing "precondition: it reads A"
               (is (not (denied? user a-t))))
             (testing "refuses the remove with 412 naming the grant"
               (is (= 412 (:status-code result)))
               (is (str/includes? (str (:message result)) (format "SELECT ON `%s`.*" (:a db)))))))
         (testing "a grant on every database made during the revoke, which clears the revoke's carve-out"
           (let [result (with-grant-made-after-revoke!
                          #(jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
                          #(outcome (fn [] (revoke! [:a]))))]
             (testing "precondition: it reads A"
               (is (not (denied? user a-t))))
             (testing "refuses the remove with 412 naming the grant"
               (is (= 412 (:status-code result)))
               (is (str/includes? (str (:message result)) "SELECT ON *.*"))))))))))

(deftest ^:synchronized revoke-under-wildcard-revoke-returns-test
  (mt/test-driver :clickhouse
    (testing "control: with SELECT on every database only, the remove returns and the user cannot read A"
      (do-with-clickhouse-workspace!
       [:a]
       (fn [{:keys [admin user db revoke!]}]
         (let [a-t (format "SELECT v FROM `%s`.t" (:a db))]
           (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:a db) (:user user))])
           (jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
           (is (= :returned (outcome #(revoke! [:a]))))
           (is (denied? user a-t))))))
    (testing "with SELECT on every database and a wildcard revoke that covers A, the remove returns"
      (do-with-clickhouse-workspace!
       [:a]
       (fn [{:keys [admin user db revoke!]}]
         (let [a-t (format "SELECT v FROM `%s`.t" (:a db))]
           (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:a db) (:user user))])
           (jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
           (jdbc/execute! admin [(format "REVOKE SELECT ON %s*.* FROM `%s`" (subs (:a db) 0 8) (:user user))])
           (testing "precondition: the user cannot read A"
             (is (denied? user a-t)))
           (is (= :returned (outcome #(revoke! [:a]))))
           (is (denied? user a-t))))))))

(deftest ^:synchronized revoke-grant-back-keeps-table-grant-under-wildcard-table-revoke-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a :s]
     (fn [{:keys [admin user db] :as ctx}]
       (let [s-t (format "SELECT v FROM `%s`.t" (:s db))
             s-u (format "SELECT v FROM `%s`.u" (:s db))]
         ;; SELECT on S, minus the tables whose names start with `u`, plus the table `u` again
         (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.u* FROM `%s`" (:s db) (:user user))])
         (jdbc/execute! admin [(format "GRANT SELECT ON `%s`.u TO `%s`" (:s db) (:user user))])
         (testing "precondition: the user reads S.t and S.u"
           (is (not (denied? user s-t)))
           (is (not (denied? user s-u))))
         (race-409! ctx [:a :s])
         (is (not (denied? user s-t)) "S.t is readable again")
         (is (not (denied? user s-u)) "S.u is readable again"))))))

(deftest ^:synchronized revoke-grant-back-keeps-database-grant-under-wildcard-revoke-test
  (mt/test-driver :clickhouse
    (do-with-clickhouse-workspace!
     [:a]
     (fn [{:keys [admin user db] :as ctx}]
       (let [a-t (format "`%s`.t" (:a db))]
         ;; SELECT on every database, minus the databases whose names start with A's first 8 characters, plus A again
         (jdbc/execute! admin [(format "REVOKE SELECT ON `%s`.* FROM `%s`" (:a db) (:user user))])
         (jdbc/execute! admin [(format "GRANT SELECT ON *.* TO `%s`" (:user user))])
         (jdbc/execute! admin [(format "REVOKE SELECT ON %s*.* FROM `%s`" (subs (:a db) 0 8) (:user user))])
         (jdbc/execute! admin [(format "GRANT SELECT ON `%s`.* TO `%s`" (:a db) (:user user))])
         (testing "precondition: the user reads A, and an INSERT into A succeeds"
           (is (not (denied? user (str "SELECT v FROM " a-t))))
           (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (2, 'a2')")))))
         (race-409! ctx [:a])
         (is (nil? (insert-error admin (str "INSERT INTO " a-t " VALUES (3, 'a3')")))
             "an INSERT into A, the definer view's source table, succeeds"))))))

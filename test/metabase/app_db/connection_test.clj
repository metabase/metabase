(ns metabase.app-db.connection-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.data-source :as mdb.data-source]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.connection :as t2.connection]
   [toucan2.core :as t2]
   [toucan2.jdbc.options :as t2.jdbc.options])
  (:import
   (com.mchange.v2.c3p0 DataSources PoolBackedDataSource WrapperConnectionPoolDataSource)
   (java.sql Connection DatabaseMetaData SQLException Savepoint)
   (java.util.concurrent Semaphore)
   (java.util.concurrent.locks ReentrantReadWriteLock)
   (javax.sql DataSource)))

(set! *warn-on-reflection* true)

(use-fixtures
  :once
  (fixtures/initialize :db))

(deftest nested-transaction-test
  (let [user-1                    (mt/random-email)
        user-2                    (mt/random-email)
        user-exists?              (fn [email]
                                    (t2/exists? :model/User :email email))
        create-user!              (fn [email]
                                    (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email)))
        transaction-exception     (Exception. "(Abort the current transaction)")
        is-transaction-exception? (fn is-transaction-exception? [e]
                                    (or (identical? e transaction-exception)
                                        (some-> (ex-cause e) is-transaction-exception?)))
        do-in-transaction         (fn [thunk]
                                    (try
                                      (t2/with-transaction []
                                        (thunk))
                                      (catch Throwable e
                                        (when-not (is-transaction-exception? e)
                                          (throw e)))))]
    (testing "inside transaction"
      (do-in-transaction
       (fn []
         (create-user! user-1)
         (is (user-exists? user-1))
         (testing "inside nested transaction"
           ;; do this on a separate thread to make sure we're not deadlocking, see
           ;; https://github.com/seancorfield/next-jdbc/issues/244
           (let [futur (future
                         (do-in-transaction
                          (fn []
                            (create-user! user-2)
                            (is (user-exists? user-2))
                            (throw transaction-exception))))]
             (is (not= ::timed-out
                       (deref futur 1000 ::timed-out)))))
         (testing "nested transaction aborted"
           (is (user-exists? user-1))
           (is (not (user-exists? user-2)))
           (throw transaction-exception)))))
    (testing "top-level transaction aborted"
      (is (not (user-exists? user-1)))
      (is (not (user-exists? user-2))))
    (testing "make sure we set autocommit back after the transaction"
      (t2/with-connection [^java.sql.Connection conn]
        (t2/with-transaction [_t-conn conn]
          ;; dummy op
          (is (false? (.getAutoCommit conn))))
        (is (true? (.getAutoCommit conn)))))
    (testing "throw error when trying to create nested transaction when nested-transaction-rule=:prohibit"
      (t2/with-connection [conn]
        (t2/with-transaction [t-conn conn]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Attempted to create nested transaction with :nested-transaction-rule set to :prohibit"
               (t2/with-transaction [_ t-conn {:nested-transaction-rule :prohibit}]))))))
    (testing "reuse transaction when creating nested transaction with nested-transaction-rule=:ignore"
      (is (not (user-exists? user-1)))
      (try
        ;; the top-level transaction cleans up everything
        (t2/with-transaction []
          ;; This transaction doesn't modify the DB. It catches the exception
          ;; from the nested transaction and sees its change because the nested
          ;; transaction doesn't set any new savepoint.
          (t2/with-transaction [t-conn]
            (try
              (t2/with-transaction [_ t-conn {:nested-transaction-rule :ignore}]
                ;; Create a user...
                (create-user! user-1)
                (is (user-exists? user-1))
                ;; and fail.
                (throw transaction-exception))
              (catch Exception e
                (when-not (is-transaction-exception? e)
                  (throw e)))))
          ;; this user has not been rolled back because of :ignore
          (is (user-exists? user-1))
          (throw transaction-exception))
        (catch Exception e
          (when-not (is-transaction-exception? e)
            (throw e))))
      (is (not (user-exists? user-1))))
    (testing "nested transaction anomalies -- this is not desired behavior"
      (testing "commit and rollback"
        (try
          (t2/with-transaction []
            (let [finished1 (Semaphore. 0)
                  finished2 (Semaphore. 0)
                  futur1 (future
                           (do-in-transaction
                            (fn []
                              (create-user! user-1)
                              (is (user-exists? user-1))
                              (.release finished1)
                              (.acquire finished2)
                              (throw transaction-exception))))
                  futur2 (future
                           (.acquire finished1)
                           (do-in-transaction
                            (fn []
                              ;; can see uncommited change
                              (is (user-exists? user-1))
                              (create-user! user-2)
                              (is (user-exists? user-2))))
                           (.release finished2))]
              @futur2
              @futur1)
            (is (not (user-exists? user-1)))
            ;; "committed" change has been rolled back
            (is (not (user-exists? user-2)))
            (throw transaction-exception))
          (catch Exception e
            (when-not (is-transaction-exception? e)
              (throw e))))))))

(deftest ^:parallel transaction-isolation-level-test
  (testing "We should always use READ_COMMITTED for the app DB (#44505)"
    (with-open [conn (.getConnection ^javax.sql.DataSource (mdb.connection/current-application-db))]
      (is (= java.sql.Connection/TRANSACTION_READ_COMMITTED
             (.getTransactionIsolation conn))))))

(deftest after-commit-callback-runs-outside-transaction-bindings-test
  (let [callback-state (promise)]
    (t2/with-transaction [_conn]
      (mdb.connection/do-after-commit
       #(deliver callback-state
                 {:current-connectable t2.connection/*current-connectable*
                  :in-transaction?     (mdb.connection/in-transaction?)})))
    (is (= {:current-connectable nil
            :in-transaction?     false}
           (deref callback-state 1000 ::timed-out)))))

(deftest after-commit-callback-does-not-leak-transaction-bindings-into-async-work-test
  ;; a future conveys dynamic bindings: neither the transaction connection nor the callback accumulator may
  ;; leak into async work a callback starts, or the future would reuse a pooled-back connection and an async
  ;; do-after-commit would enqueue into the already-drained accumulator and never run
  (let [conveyed-connectable (promise)
        async-callback-ran   (promise)]
    (t2/with-transaction [_conn]
      (mdb.connection/do-after-commit
       (fn []
         (future
           (deliver conveyed-connectable t2.connection/*current-connectable*)
           (mdb.connection/do-after-commit #(deliver async-callback-ran true))))))
    (is (nil? (deref conveyed-connectable 1000 ::timed-out)))
    (is (true? (deref async-callback-ran 1000 ::timed-out)))))

(deftest after-commit-callbacks-from-rolled-back-nested-transaction-are-discarded-test
  (let [calls         (atom [])
        rollback-ex   (ex-info "Rollback nested transaction" {})
        register-call #(mdb.connection/do-after-commit (fn [] (swap! calls conj %)))]
    (t2/with-transaction [conn]
      (register-call :outer-before)
      (is (thrown?
           Exception
           (t2/with-transaction [_ conn]
             (register-call :nested)
             (throw rollback-ex))))
      (register-call :outer-after))
    (is (= [:outer-before :outer-after] @calls))))

(deftest after-commit-callbacks-discarded-even-when-savepoint-rollback-throws-test
  (let [calls     (atom [])
        mock-conn (reify Connection
                    (rollback [_ _savepoint] (throw (ex-info "Rollback error" {})))
                    (setAutoCommit [_ _])
                    (getAutoCommit [_] true)
                    (isWrapperFor [_ _] false)
                    (setSavepoint [_])
                    (commit [_]))]
    (binding [t2.connection/*current-connectable* mock-conn]
      ;; The nested callback is discarded even though rollback throws. The outer scope then refuses to commit
      ;; because the nested writes remain pending, so its callbacks do not run either.
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"Not committing"
           (t2/with-transaction [_conn]
             (mdb.connection/do-after-commit (fn [] (swap! calls conj :outer)))
             ;; The nested body registers a callback and throws; its savepoint rollback also throws.
             (is (thrown?
                  Exception
                  (t2/with-transaction [_]
                    (mdb.connection/do-after-commit (fn [] (swap! calls conj :nested)))
                    (throw (ex-info "boom" {})))))))))
    (is (= [] @calls))))

(deftest after-commit-callback-registering-another-runs-it-immediately-test
  (let [calls (atom [])]
    (t2/with-transaction [_conn]
      (mdb.connection/do-after-commit
       (fn []
         (swap! calls conj :a)
         ;; the run binds *end-callbacks* to nil, so a do-after-commit here runs immediately (we are
         ;; logically outside the transaction) rather than enqueuing for a later pass
         (mdb.connection/do-after-commit (fn [] (swap! calls conj :nested-from-a)))))
      (mdb.connection/do-after-commit (fn [] (swap! calls conj :b))))
    (is (= [:a :nested-from-a :b] @calls))))

(deftest after-commit-callback-registered-after-the-commit-runs-immediately-test
  ;; A thread started inside a transaction keeps the transaction's bindings after it ends, so its do-after-commit
  ;; still finds that transaction's callbacks. They have already run, and a thunk added to them would never run.
  (let [committed      (promise)
        callback-state (promise)]
    (t2/with-transaction [_conn]
      (future
        @committed
        (mdb.connection/do-after-commit
         #(deliver callback-state
                   {:current-connectable t2.connection/*current-connectable*
                    :in-transaction?     (mdb.connection/in-transaction?)
                    :transaction-state   (mdb.connection/transaction-state)
                    :before-commit-ran?  (let [ran? (atom false)]
                                           (mdb.connection/do-before-commit (fn [] (reset! ran? true)))
                                           @ran?)}))))
    (deliver committed true)
    (is (= {:current-connectable nil
            :in-transaction?     false
            :transaction-state   nil
            :before-commit-ran?  true}
           (deref callback-state 1000 ::timed-out)))))

(deftest after-commit-callback-registered-after-a-rollback-never-runs-test
  (let [rolled-back (promise)
        calls       (atom [])
        worker      (t2/with-transaction [_conn nil {:rollback-only true}]
                      (future
                        @rolled-back
                        (mdb.connection/do-after-commit (fn [] (swap! calls conj :late)))
                        :done))]
    (deliver rolled-back true)
    (is (= :done (deref worker 1000 ::timed-out)))
    (is (= [] @calls))))

(deftest after-commit-callback-registered-after-the-commit-does-not-throw-test
  ;; `bound-fn` keeps the transaction's bindings the way a thread started inside it would.
  (let [register-late (t2/with-transaction [_conn]
                        (bound-fn []
                          (mdb.connection/do-after-commit #(throw (ex-info "Callback error" {})))))]
    (is (nil? (register-late)))))

(defn- do-transaction-ending
  "Call `f` in a transaction on `connectable` that commits, or rolls back if `rollback?`, and return its result."
  [connectable rollback? f]
  (if rollback?
    (t2/with-transaction [_conn connectable {:rollback-only true}]
      (f))
    (t2/with-transaction [_conn connectable]
      (f))))

(deftest transaction-opened-after-the-outer-one-ends-is-its-own-transaction-test
  ;; A caller that kept the bindings of a finished transaction is no longer inside it.
  ;; A transaction it opens must commit and roll back on its own, not as a nested scope of the finished one.
  ;; The enclosing `with-connection` keeps the connection open after the first transaction ends.
  (letfn [(late-transaction-events [outer-rolls-back? body]
            (let [events (atom [])]
              (t2/with-connection [conn]
                (let [open-late (do-transaction-ending
                                 conn outer-rolls-back?
                                 (fn []
                                   (bound-fn []
                                     (try
                                       (t2/with-transaction [_conn]
                                         (mdb.connection/do-after-commit #(swap! events conj :callback))
                                         (swap! events conj :body)
                                         (body))
                                       (catch Exception _
                                         (swap! events conj :rolled-back))))))]
                  (open-late)))
              @events))]
    (doseq [[outer-end outer-rolls-back?] {"committed" false, "rolled back" true}]
      (testing (str "after the outer transaction " outer-end)
        (testing "its after-commit callback waits for its own commit"
          (is (= [:body :callback]
                 (late-transaction-events outer-rolls-back? (fn [])))))
        (testing "its after-commit callback never runs if it rolls back"
          (is (= [:body :rolled-back]
                 (late-transaction-events outer-rolls-back? #(throw (ex-info "Roll back" {}))))))))))

(deftest caller-that-outlived-its-transaction-is-outside-it-test
  (letfn [(transaction-view []
            {:in-transaction?    (mdb.connection/in-transaction?)
             :transaction-state? (some? (mdb.connection/transaction-state))
             :before-commit      (let [outcome (atom :deferred)]
                                   (mdb.connection/do-before-commit
                                    #(reset! outcome (if t2.connection/*current-connectable*
                                                       :ran-on-the-old-connection
                                                       :ran-outside-a-transaction)))
                                   @outcome)})]
    (doseq [[outer-end rolls-back?] {"committed" false, "rolled back" true}]
      (testing (str "after the transaction " outer-end)
        (let [[inside view-afterwards] (do-transaction-ending
                                        nil rolls-back?
                                        (fn []
                                          [(transaction-view) (bound-fn [] (transaction-view))]))]
          (is (= {:inside     {:in-transaction? true, :transaction-state? true, :before-commit :deferred}
                  :afterwards {:in-transaction?    false
                               :transaction-state? false
                               :before-commit      :ran-outside-a-transaction}}
                 {:inside     inside
                  :afterwards (view-afterwards)})))))))

(deftest nested-transaction-rolling-back-after-the-outer-commit-test
  ;; The nested scope opens while there are still callbacks to count, and rolls back after they have run.
  ;; The outer commit has destroyed its savepoint, so the rollback fails. That database error is the one to report.
  (let [nested-open (promise)
        committed   (promise)]
    (t2/with-connection [conn]
      (let [worker (t2/with-transaction [_conn conn]
                     (let [nested (future
                                    (try
                                      (t2/with-transaction [_conn]
                                        (deliver nested-open true)
                                        @committed
                                        (throw (ex-info "Roll back nested" {})))
                                      (catch Exception e
                                        (:rollback-error (ex-data e)))))]
                       (deref nested-open 1000 ::timed-out)
                       nested))]
        (deliver committed true)
        (is (instance? SQLException (deref worker 1000 ::timed-out)))))))

(deftest rollback-only-transaction-rolls-back-and-discards-callbacks-test
  (let [email (mt/random-email)
        calls (atom [])]
    (try
      (is (= :result
             (t2/with-transaction [_conn nil {:rollback-only true}]
               (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email))
               (mdb.connection/do-before-commit (fn [] (swap! calls conj :before)))
               (mdb.connection/do-after-commit (fn [] (swap! calls conj :after)))
               :result))
          "a requested rollback returns the transaction body's result")
      (is (not (t2/exists? :model/User :email email))
          "a successful rollback-only transaction does not commit its writes")
      (is (= [] @calls)
          "neither before- nor after-commit callbacks run when no commit occurs")
      (finally
        (t2/delete! :model/User :email email)))))

(deftest after-rollback-callback-test
  (let [run (fn [body]
              (let [calls (atom [])
                    note! (fn [k] (mdb.connection/do-after-rollback
                                   #(swap! calls conj [k (mdb.connection/in-transaction?)])))]
                (try (body note!) (catch clojure.lang.ExceptionInfo _))
                @calls))]
    (testing "an outermost rollback runs the callback outside the transaction"
      (is (= [[:a false]]
             (run (fn [note!] (t2/with-transaction [_conn] (note! :a) (throw (ex-info "roll back" {}))))))))
    (testing "a rollback-only scope runs it"
      (is (= [[:a false]]
             (run (fn [note!] (t2/with-transaction [_conn nil {:rollback-only true}] (note! :a)))))))
    (testing "a commit does not"
      (is (= [] (run (fn [note!] (t2/with-transaction [_conn] (note! :a)))))))
    (testing "outside a transaction it never runs"
      (is (= [] (run (fn [note!] (note! :a))))))
    (testing "a nested rollback runs the nested scope's callbacks at once, inside the enclosing transaction"
      (is (= [[:nested true]]
             (run (fn [note!]
                    (t2/with-transaction [_conn]
                      (note! :outer)
                      (t2/with-transaction [_conn nil {:rollback-only true}]
                        (note! :nested))))))))
    (testing "an enclosing rollback runs the callbacks of a nested scope that succeeded"
      (is (= [[:outer false] [:nested false]]
             (run (fn [note!]
                    (t2/with-transaction [_conn]
                      (note! :outer)
                      (t2/with-transaction [_conn]
                        (note! :nested))
                      (throw (ex-info "roll back" {}))))))))
    (testing "a callback registered after the rollback, by a thread started inside the transaction, runs at once"
      (let [register-late (t2/with-transaction [_conn nil {:rollback-only true}]
                            (bound-fn [f] (mdb.connection/do-after-rollback f)))
            ran?          (atom false)]
        (register-late #(reset! ran? true))
        (is @ran?)))))

(deftest with-temp-rollback-boundary-discards-after-commit-callback-test
  (let [calls (atom [])]
    (mt/with-temp [:model/User _user]
      (mdb.connection/do-after-commit (fn [] (swap! calls conj :after))))
    (is (= [] @calls)
        "with-temp exits through rollback-only, so its deferred callback must not run")))

(deftest nested-rollback-only-transaction-restores-savepoint-state-test
  (let [email (mt/random-email)
        calls (atom [])]
    (try
      (t2/with-transaction [conn]
        (swap! mdb.connection/*transaction-state* assoc :outer "kept")
        (mdb.connection/do-before-commit (fn [] (swap! calls conj :outer-before)))
        (mdb.connection/do-after-commit (fn [] (swap! calls conj :outer-after)))
        (is (= :nested-result
               (t2/with-transaction [_ conn {:rollback-only true}]
                 (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email))
                 (swap! mdb.connection/*transaction-state* assoc :nested "discarded")
                 (mdb.connection/do-before-commit (fn [] (swap! calls conj :nested-before)))
                 (mdb.connection/do-after-commit (fn [] (swap! calls conj :nested-after)))
                 :nested-result)))
        (is (not (t2/exists? :model/User :email email))
            "the nested write is rolled back to its savepoint")
        (is (= {:outer "kept"} @mdb.connection/*transaction-state*)
            "transaction state is restored to its pre-savepoint value"))
      (is (= [:outer-before :outer-after] @calls)
          "only callbacks registered outside the rolled-back nested transaction run")
      (is (not (t2/exists? :model/User :email email)))
      (finally
        (t2/delete! :model/User :email email)))))

(deftest unsupported-transaction-options-are-rejected-test
  (t2/with-connection [conn]
    (let [e (is (thrown?
                 clojure.lang.ExceptionInfo
                 (t2/with-transaction [_ conn {:read-only true}])))]
      (is (= "Unsupported transaction options: [:read-only]" (ex-message e)))
      (is (= [:read-only] (:unsupported-options (ex-data e)))))))

(deftest rollback-only-with-ignored-nesting-is-rejected-test
  (testing ":ignore skips the savepoint :rollback-only needs, so the pair is rejected at every depth"
    (let [msg #"Cannot combine :rollback-only with :nested-transaction-rule :ignore"]
      (testing "outside a transaction"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo msg
             (t2/with-transaction [_ nil {:nested-transaction-rule :ignore :rollback-only true}]))))
      (testing "inside a transaction"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo msg
             (t2/with-transaction [conn nil {:rollback-only true}]
               (t2/with-transaction [_ conn {:nested-transaction-rule :ignore :rollback-only true}]))))))))

(deftest failed-nested-rollback-only-blocks-the-outer-commit-test
  (testing "swallowing the error from a failed rollback-only rollback must not let the outer scope commit it"
    ;; Track autocommit instead of pinning it to true so only the outermost scope believes it owns the connection.
    ;; Pinning it would make the nested scope install another rollback and hide the behavior under test.
    (let [calls     (atom [])
          auto?     (atom true)
          mock-conn (reify Connection
                      (rollback [_ _savepoint]
                        (throw (ex-info "Savepoint rollback error" {})))
                      (rollback [_] (swap! calls conj :rollback))
                      (commit [_] (swap! calls conj :commit))
                      (setAutoCommit [_ v] (reset! auto? v))
                      (getAutoCommit [_] @auto?)
                      (isWrapperFor [_ _] false)
                      (setSavepoint [_]))]
      (binding [t2.connection/*current-connectable* mock-conn]
        (let [e (is (thrown? Exception
                             (t2/with-transaction [conn]
                               (try
                                 (t2/with-transaction [_ conn {:rollback-only true}] :nested)
                                 (catch Exception _ :swallowed))
                               :outer)))]
          (is (re-find #"Not committing" (ex-message e)))))
      (is (= #{:rollback} (set @calls))
          "the tree is rolled back, and never committed"))))

(deftest a-vanished-savepoint-still-blocks-the-outer-commit-test
  (testing "a savepoint the server already discarded says nothing about what was written after it"
    ;; MySQL and MariaDB raise 1305 and PostgreSQL 3B001 after the transaction ends -- when a deadlock is broken or
    ;; DDL commits implicitly. Writes made after that point sit in a fresh transaction and are
    ;; still pending, so the tree must not commit.
    (doseq [[label sqlstate error-code] [["MySQL 1305" "42000" 1305]
                                         ["PostgreSQL 3B001" "3B001" 0]]]
      (testing label
        (let [calls     (atom [])
              auto?     (atom true)
              mock-conn (reify Connection
                          (rollback [_ _savepoint]
                            (throw (SQLException. "SAVEPOINT does not exist" ^String sqlstate ^int error-code)))
                          (rollback [_] (swap! calls conj :rollback))
                          (commit [_] (swap! calls conj :commit))
                          (setAutoCommit [_ v] (reset! auto? v))
                          (getAutoCommit [_] @auto?)
                          (isWrapperFor [_ _] false)
                          (setSavepoint [_]))]
          (binding [t2.connection/*current-connectable* mock-conn]
            (let [e (is (thrown? Exception
                                 (t2/with-transaction [conn]
                                   (try
                                     (t2/with-transaction [_ conn {:rollback-only true}] :nested)
                                     (catch Exception _ :swallowed))
                                   :outer)))]
              (is (re-find #"Not committing" (ex-message e)))))
          (is (= #{:rollback} (set @calls))
              "the tree is rolled back, and never committed"))))))

(deftest failed-savepoint-rollback-still-restores-transaction-state-test
  (testing "a nested scope whose savepoint rollback throws must not leave its state visible to the outer scope"
    (let [mock-conn (reify Connection
                      (rollback [_ _savepoint]
                        (throw (ex-info "Rollback error" {})))
                      (rollback [_])
                      (setAutoCommit [_ _])
                      (getAutoCommit [_] true)
                      (isWrapperFor [_ _] false)
                      (setSavepoint [_])
                      (commit [_]))]
      (binding [t2.connection/*current-connectable* mock-conn]
        ;; The outer scope refuses to commit because the nested writes could not be rolled back and remain pending.
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Not committing"
             (t2/with-transaction [conn]
               (swap! mdb.connection/*transaction-state* assoc :outer "kept")
               (is (thrown? Exception
                            (t2/with-transaction [_ conn]
                              (swap! mdb.connection/*transaction-state* assoc :nested "discarded")
                              (throw (ex-info "Original error" {})))))
               (is (= {:outer "kept"} @mdb.connection/*transaction-state*)))))))))

(defn- savepoint-losing-connection
  "A connection whose savepoint rollback always fails, as it does once something inside the transaction has committed
  it -- DDL does that implicitly on H2 and MySQL. Records the calls made on it in `calls`."
  ^Connection [calls]
  (reify Connection
    (rollback [_ _savepoint]
      (throw (ex-info "Savepoint rollback error" {})))
    (rollback [_] (swap! calls conj :rollback))
    (commit [_] (swap! calls conj :commit))
    (setAutoCommit [_ _])
    (getAutoCommit [_] true)
    (isWrapperFor [_ _] false)
    (setSavepoint [_])))

(deftest failed-rollback-only-rollback-throws-in-tests-test
  (testing "an outermost rollback-only that cannot roll back fails the test that caused it"
    ;; Its writes are durable by now, so they would otherwise show up in every later test.
    (let [calls (atom [])]
      (binding [t2.connection/*current-connectable* (savepoint-losing-connection calls)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Could not roll back a rollback-only transaction.*leak into every later test"
             (t2/with-transaction [_ nil {:rollback-only true}] :result))))
      (is (= [:rollback] @calls)
          "the connection is rolled back outright, never committed"))))

(deftest failed-rollback-only-rollback-discards-the-transaction-test
  (testing "outside tests the same failure warns and discards what is still pending"
    ;; Those writes are already durable, so only any remaining pending work can be rolled back.
    (let [calls (atom [])]
      (binding [t2.connection/*current-connectable* (savepoint-losing-connection calls)]
        (with-redefs [config/is-test? false]
          (is (= :result (t2/with-transaction [_ nil {:rollback-only true}] :result))
              "the body's result is still returned")))
      (is (= [:rollback] @calls)
          "the connection is rolled back outright, never committed"))))

(deftest rollback-error-handling
  (testing "rollback error handling"
    (let [mock-conn (reify Connection
                      (rollback [_ _savepoint]
                        (throw (ex-info "Rollback error" {})))
                      (rollback [_])
                      (setAutoCommit [_ _])
                      (getAutoCommit [_] true)
                      (isWrapperFor [_ _] false)
                      (setSavepoint [_])
                      (commit [_]))]
      (binding [t2.connection/*current-connectable* mock-conn]
        (let [e (is (thrown? Exception
                             (t2/with-transaction [_t-conn] (throw (ex-info "Original error" {})))))]
          (is (= "Error rolling back after previous error: Original error" (ex-message e)))
          (is (= "Rollback error" (-> e ex-data :rollback-error ex-message)))
          (is (= "Original error" (-> e ex-cause ex-message))))))))

(deftest exception-when-resetting-autocommit-does-not-mask-original-exception-test
  (testing "when setAutoCommit fails in finally block, the original exception is not masked"
    (let [msg "Original transaction error"
          autocommit-reset-called (volatile! false)
          mock-conn  (reify Connection
                       (rollback [_ _savepoint])
                       (setAutoCommit [_ value]
                         (when value
                           (vreset! autocommit-reset-called true)
                           ;; Simulate setAutoCommit(true) failing in the finally block
                           (throw (ex-info (str "setAutoCommit failed, hiding " msg) {}))))
                       (getAutoCommit [_] true)
                       (isWrapperFor [_ _] false)
                       (setSavepoint [_])
                       (commit [_]))]
      (binding [t2.connection/*current-connectable* mock-conn]
        (let [e (is (thrown? clojure.lang.ExceptionInfo
                             (t2/with-transaction [_t-conn]
                               (throw (ex-info msg {})))))]
          ;; The original exception should be thrown, not the setAutoCommit exception
          (is (= msg (ex-message e))))
        (is (true? @autocommit-reset-called))))))

(defn- recording-connection
  "Mock connection recording savepoint, rollback, and commit calls in `calls`."
  [calls]
  (let [sp-count (atom 0)
        auto?    (atom true)]
    (reify Connection
      (setAutoCommit [_ v] (reset! auto? v))
      (getAutoCommit [_] @auto?)
      (isWrapperFor [_ _] false)
      (setSavepoint [_]
        (let [n (swap! sp-count inc)]
          (swap! calls conj [:set n])
          (reify Savepoint
            (getSavepointId [_] n))))
      (releaseSavepoint [_ savepoint]
        (swap! calls conj [:release (.getSavepointId ^Savepoint savepoint)]))
      (rollback [_ savepoint]
        (swap! calls conj [:rollback (.getSavepointId ^Savepoint savepoint)]))
      (rollback [_]
        (swap! calls conj [:rollback-connection]))
      (commit [_]
        (swap! calls conj [:commit])))))

(deftest nested-transaction-savepoint-lifecycle-test
  (let [calls (atom [])]
    (binding [t2.connection/*current-connectable* (recording-connection calls)]
      (testing "a successful nested transaction releases its savepoint; the outermost commits without releasing"
        (t2/with-transaction [_]
          (t2/with-transaction [_]))
        (is (= [[:set 1] [:set 2] [:release 2] [:commit]]
               @calls))))
    (let [calls (atom [])]
      (binding [t2.connection/*current-connectable* (recording-connection calls)]
        (testing "a failed nested transaction rolls back to its savepoint without releasing it"
          (t2/with-transaction [_]
            (is (thrown-with-msg?
                 Exception #"boom"
                 (t2/with-transaction [_]
                   (throw (ex-info "boom" {}))))))
          (is (= [[:set 1] [:set 2] [:rollback 2] [:commit]]
                 @calls)))))
    (let [calls (atom [])]
      (binding [t2.connection/*current-connectable* (recording-connection calls)]
        (testing "deeper nesting releases innermost first"
          (t2/with-transaction [_]
            (t2/with-transaction [_]
              (t2/with-transaction [_])))
          (is (= [[:set 1] [:set 2] [:set 3] [:release 3] [:release 2] [:commit]]
                 @calls)))))))

(defn- await-step
  [p]
  (let [v (deref p 10000 ::timeout)]
    (is (not= ::timeout v) "sibling thread did not reach the expected step")
    v))

;; A `future` started inside a transaction inherits its bindings and runs nested scopes on the same connection.
(deftest concurrent-nested-transaction-savepoint-test
  (testing "a scope that finishes while a later sibling is still running leaves its savepoint until the sibling finishes"
    (let [calls  (atom [])
          t1-in  (promise)
          t2-in  (promise)
          t1-out (promise)]
      (binding [t2.connection/*current-connectable* (recording-connection calls)]
        (t2/with-transaction [_]
          (let [t1 (future
                     (t2/with-transaction [_]
                       (deliver t1-in true)
                       (await-step t2-in))
                     (deliver t1-out true))
                t2 (future
                     (await-step t1-in)
                     (t2/with-transaction [_]
                       (deliver t2-in true)
                       (await-step t1-out)))]
            (await-step t1)
            (await-step t2))))
      (is (= [[:set 1] [:set 2] [:set 3] [:release 2] [:commit]]
             @calls))))
  (testing "a sibling that rolls back destroys later savepoints, so their scopes no longer try to release them"
    (let [calls  (atom [])
          t1-in  (promise)
          t2-in  (promise)
          t1-out (promise)]
      (binding [t2.connection/*current-connectable* (recording-connection calls)]
        (t2/with-transaction [_]
          (let [t1 (future
                     (try
                       (t2/with-transaction [_]
                         (deliver t1-in true)
                         (await-step t2-in)
                         (throw (ex-info "boom" {})))
                       (catch Exception _)
                       (finally
                         (deliver t1-out true))))
                t2 (future
                     (await-step t1-in)
                     (t2/with-transaction [_]
                       (deliver t2-in true)
                       (await-step t1-out)))]
            (await-step t1)
            (await-step t2))))
      (is (= [[:set 1] [:set 2] [:set 3] [:rollback 2] [:commit]]
             @calls)))))

(deftest released-savepoint-preserves-rollback-semantics-test
  (let [user-1       (mt/random-email)
        user-2       (mt/random-email)
        user-exists? (fn [email] (t2/exists? :model/User :email email))
        create-user! (fn [email] (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email)))
        ;; toucan2 rebuilds ExceptionInfos to attach its context trace (preserving ex-data but not identity
        ;; or the cause chain), so detect our abort by an ex-data marker rather than identity
        outer-abort  (ex-info "(Abort the outer transaction)" {::outer-abort true})
        outer-abort? (fn outer-abort? [e]
                       (boolean (or (::outer-abort (ex-data e))
                                    (some-> (ex-cause e) outer-abort?))))]
    (try
      (t2/with-transaction [conn]
        (t2/with-transaction [_ conn]
          (create-user! user-1))
        (testing "work from a successful nested transaction is visible in the outer transaction after release"
          (is (user-exists? user-1)))
        (is (thrown-with-msg?
             Exception #"Abort the sibling"
             (t2/with-transaction [_ conn]
               (create-user! user-2)
               (throw (ex-info "(Abort the sibling)" {})))))
        (testing "a later sibling nested transaction rolls back only its own work"
          (is (user-exists? user-1))
          (is (not (user-exists? user-2))))
        (throw outer-abort))
      (catch Exception e
        (when-not (outer-abort? e)
          (throw e))))
    (testing "rolling back the outer transaction undoes work from a released nested transaction"
      (is (not (user-exists? user-1)))
      (is (not (user-exists? user-2))))))

;;; ------------------------------ before-commit + transaction-state ------------------------------
;;; The mq transactional outbox relies on this machinery: it inserts its rows from a before-commit
;;; callback (so they commit atomically with the business transaction) and stashes the ids in
;;; transaction-state to publish them from an after-commit callback once the commit lands.

(deftest do-before-commit-runs-immediately-outside-transaction-test
  (let [calls (atom [])]
    (mdb.connection/do-before-commit (fn [] (swap! calls conj :ran)))
    (is (= [:ran] @calls) "outside a transaction do-before-commit runs the thunk immediately")))

(deftest before-commit-callbacks-run-before-commit-and-commit-their-writes-test
  (let [email (mt/random-email)
        order (atom [])]
    (try
      (t2/with-transaction [_conn]
        (mdb.connection/do-before-commit
         (fn []
           (swap! order conj :before-commit)
           (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email))))
        (swap! order conj :body)
        (is (= [:body] @order) "before-commit callback has not run during the body"))
      (is (= [:body :before-commit] @order)
          "before-commit runs after the body returns, as part of the commit sequence")
      (is (t2/exists? :model/User :email email)
          "a row inserted from a before-commit callback commits with the transaction")
      (finally
        (t2/delete! :model/User :email email)))))

(deftest before-commit-callbacks-not-run-on-rollback-test
  (let [calls (atom [])]
    (is (thrown?
         Exception
         (t2/with-transaction [_conn]
           (mdb.connection/do-before-commit (fn [] (swap! calls conj :should-not-run)))
           (throw (ex-info "force rollback" {})))))
    (is (= [] @calls) "before-commit callbacks do not run when the transaction rolls back")))

(deftest throwing-before-commit-rolls-back-the-transaction-test
  (let [email (mt/random-email)]
    (try
      (is (thrown-with-msg?
           Exception #"boom"
           (t2/with-transaction [_conn]
             (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email))
             (is (t2/exists? :model/User :email email) "row is visible inside the transaction")
             (mdb.connection/do-before-commit (fn [] (throw (ex-info "boom" {})))))))
      (is (not (t2/exists? :model/User :email email))
          "the business write rolls back when a before-commit callback throws")
      (finally
        (t2/delete! :model/User :email email)))))

(deftest before-commit-callbacks-from-rolled-back-nested-transaction-are-discarded-test
  (let [calls (atom [])]
    (t2/with-transaction [conn]
      (mdb.connection/do-before-commit (fn [] (swap! calls conj :outer)))
      (is (thrown?
           Exception
           (t2/with-transaction [_ conn]
             (mdb.connection/do-before-commit (fn [] (swap! calls conj :nested-should-not-run)))
             (throw (ex-info "force savepoint rollback" {}))))))
    (is (= [:outer] @calls)
        "only the outer before-commit callback runs; the rolled-back nested one is discarded")))

(deftest before-commit-can-schedule-after-commit-test
  ;; the mq transactional outbox works this way: a before-commit callback does its DB write, then
  ;; schedules the post-commit publish over what it just wrote.
  (let [order (atom [])]
    (t2/with-transaction [_conn]
      (mdb.connection/do-before-commit
       (fn []
         (swap! order conj :before)
         (mdb.connection/do-after-commit (fn [] (swap! order conj :after))))))
    (is (= [:before :after] @order)
        "an after-commit scheduled from a before-commit runs after the transaction commits")))

(deftest transaction-state-shared-across-nested-transactions-test
  (t2/with-transaction [conn]
    (let [outer-state mdb.connection/*transaction-state*]
      (is (some? outer-state) "transaction-state is bound inside a transaction")
      (t2/with-transaction [_ conn]
        (is (identical? outer-state mdb.connection/*transaction-state*)
            "nested transactions share the same transaction-state atom"))))
  (is (nil? mdb.connection/*transaction-state*) "transaction-state is nil outside a transaction"))

(deftest transaction-state-from-rolled-back-nested-transaction-is-discarded-test
  (t2/with-transaction [conn]
    (swap! mdb.connection/*transaction-state* assoc :outer-key "outer-val")
    (is (thrown?
         Exception
         (t2/with-transaction [_ conn]
           (swap! mdb.connection/*transaction-state* assoc :inner-key "inner-val")
           (throw (ex-info "force savepoint rollback" {})))))
    (is (= {:outer-key "outer-val"} @mdb.connection/*transaction-state*)
        "data stashed by a rolled-back nested transaction is discarded from transaction-state")))

(deftest unshared-connection-not-bound-during-use-test
  (mdb.connection/with-unshared-connection [conn]
    (testing "explicitly passing the unshared connection works, but it is never bound as *current-connectable*"
      (let [rows (reduce (fn [acc row]
                           ;; the contract is nil, not merely "not this connection": while an unshared
                           ;; connection is in use there is no ambient connection at all
                           (is (nil? t2.connection/*current-connectable*)
                               "ambient resolution must be suppressed mid-reduction")
                           (conj acc (into {} row)))
                         []
                         (t2/reducible-query conn {:select [[[:inline 1] :x]]}))]
        (is (= 1 (count rows)))))
    (testing "a transaction opened while the unshared connection is in use gets its own connection"
      (reduce (fn [_ _row]
                (t2/with-transaction [tx-conn]
                  (is (not (identical? tx-conn conn)))))
              nil
              (t2/reducible-query conn {:select [[[:inline 1] :x]]})))))

(deftest unshared-connection-borrower-work-commits-independently-test
  (let [email (mt/random-email)]
    (try
      (testing "toucan work while the unshared connection is in use commits on its own connection"
        (mdb.connection/with-unshared-connection [conn]
          ;; open a transaction on the unshared connection that is never committed: if the insert below
          ;; wrongly rode this connection, it would be rolled back at pool check-in and the user would not exist
          (.setAutoCommit ^Connection conn false)
          (reduce (fn [_ _row]
                    (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email)))
                  nil
                  (t2/reducible-query conn {:select [[[:inline 1] :x]]})))
        (is (t2/exists? :model/User :email email)))
      (finally
        (t2/delete! :model/User :email email)))))

(deftest unshared-connection-postgres-portal-survival-test
  ;; postgres streams a result set through a portal that dies if anything commits on the connection
  ;; mid-iteration -- the failure mode that forced the revert of #76645. Other appdbs buffer, so there is
  ;; nothing to kill.
  (when (= (mdb.connection/db-type) :postgres)
    (let [portal-death? (fn [e]
                          (loop [e e]
                            (cond
                              (nil? e)                                    false
                              (re-find #"portal" (str (ex-message e)))    true
                              :else                                       (recur (ex-cause e)))))
          stream!       (fn [^Connection conn]
                          ;; fetch-size + autocommit off = pg streams through a portal
                          (.setAutoCommit conn false)
                          (binding [t2.jdbc.options/*options* {:fetch-size 50}]
                            (reduce (fn [n _row]
                                      ;; unrelated toucan work mid-stream, resolved ambiently, that commits
                                      (when (= n 30)
                                        (t2/with-transaction [_]
                                          (t2/query {:select [[[:inline 1] :one]]})))
                                      (inc n))
                                    0
                                    (t2/reducible-query conn {:with-recursive [[:series
                                                                                ^:allow-subquery
                                                                                {:union-all [^:allow-subquery {:select [[[:inline 1] :g]]}
                                                                                             ^:allow-subquery {:select [[[:+ :g 1] :g]]
                                                                                                               :from   [:series]
                                                                                                               :where  [:< :g 1000]}]}]]
                                                              :select         [:g]
                                                              :from           [:series]}))))]
      (testing "control: an ordinary connection is ambiently visible mid-reduction; the borrower commit kills the portal"
        (with-open [^Connection raw (.getConnection (mdb.connection/data-source))]
          (let [e (try (stream! raw) nil (catch Throwable e e))]
            (is (portal-death? e)))
          (.rollback raw)
          (.setAutoCommit raw true)))
      (testing "an unshared connection is invisible to the borrower; the portal survives"
        (mdb.connection/with-unshared-connection [conn]
          (is (= 1000 (stream! conn))))))))

(deftest unshared-connection-uncommitted-work-rolls-back-on-close-test
  ;; the with-unshared-connection docstring promises the pool resets state on check-in, rolling
  ;; back any unresolved transaction — the same mechanism the detached cluster lock relies on to
  ;; release its row locks after a body throw. Pin the rollback itself.
  (let [lock-name "connection-test/unshared-rollback"]
    (try
      (mdb.connection/with-unshared-connection [conn]
        (.setAutoCommit ^Connection conn false)
        (t2/query-one conn {:insert-into :metabase_cluster_lock
                            :columns     [:lock_name]
                            :values      [[lock-name]]})
        (testing "the write is visible on the unshared connection before close"
          (is (= 1 (count (t2/query conn {:select [:*] :from [:metabase_cluster_lock] :where [:= :lock_name lock-name]}))))))
      (testing "the uncommitted write vanished at pool check-in"
        (is (not (t2/exists? :metabase_cluster_lock :lock_name lock-name))))
      (finally
        (t2/delete! :metabase_cluster_lock :lock_name lock-name)))))

(deftest quartz-data-source-pool-construction-test
  (testing "with :create-pool? true, the Quartz job store gets its own (smaller) c3p0 pool"
    (let [data-source (mdb.data-source/raw-connection-string->DataSource "jdbc:h2:mem:quartz-pool-construction-test")
          app-db      (mdb.connection/application-db :h2 data-source :create-pool? true)]
      (try
        (let [^PoolBackedDataSource main   (:data-source app-db)
              ^PoolBackedDataSource quartz (:quartz-data-source app-db)]
          (is (instance? PoolBackedDataSource main))
          (is (instance? PoolBackedDataSource quartz))
          (is (not (identical? main quartz)))
          (is (= "metabase-h2-quartz" (.getDataSourceName quartz)))
          (let [^WrapperConnectionPoolDataSource pool-config (.getConnectionPoolDataSource quartz)]
            (is (= 5 (.getMaxPoolSize pool-config)))
            (is (= 1 (.getMinPoolSize pool-config)))
            (is (= 1 (.getInitialPoolSize pool-config)))))
        (finally
          (DataSources/destroy ^javax.sql.DataSource (:data-source app-db))
          (DataSources/destroy ^javax.sql.DataSource (:quartz-data-source app-db)))))))

(deftest quartz-data-source-rejects-pre-pooled-test
  (testing ":create-pool? true with an already-pooled data-source throws instead of silently sharing one pool"
    (let [data-source (mdb.data-source/raw-connection-string->DataSource "jdbc:h2:mem:quartz-pre-pooled-test")
          pre-pooled  (DataSources/pooledDataSource ^javax.sql.DataSource data-source)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already-pooled"
                              (mdb.connection/application-db :h2 pre-pooled :create-pool? true)))
        (finally
          (DataSources/destroy pre-pooled))))))

(deftest quartz-data-source-no-pool-test
  (testing "with :create-pool? false, the Quartz data source is just the raw data source itself"
    (let [data-source (mdb.data-source/raw-connection-string->DataSource "jdbc:h2:mem:quartz-no-pool-test")
          app-db      (mdb.connection/application-db :h2 data-source)]
      (is (identical? data-source (:data-source app-db)))
      (is (identical? data-source (:quartz-data-source app-db))))))

(deftest quartz-data-source-respects-lock-test
  (testing "acquiring a Quartz connection blocks while the application DB write lock is held"
    (let [data-source (mdb.data-source/raw-connection-string->DataSource
                       "jdbc:h2:mem:quartz-lock-test;DB_CLOSE_DELAY=-1")
          app-db      (mdb.connection/application-db :h2 data-source)]
      (mdb.connection/with-application-db app-db
        (let [quartz-ds                    (mdb.connection/quartz-data-source)
              ^ReentrantReadWriteLock lock (:lock app-db)]
          (.. lock writeLock lock)
          (let [acquire (future
                          (with-open [^Connection conn (.getConnection quartz-ds)]
                            (instance? Connection conn)))]
            (try
              (is (= ::blocked (deref acquire 300 ::blocked))
                  "getConnection should block while the write lock is held")
              (finally
                (.. lock writeLock unlock)))
            (is (true? (deref acquire 5000 ::timed-out))
                "getConnection should proceed once the write lock is released")))))))

(defn- product-data-source
  "A data source whose connections report `product`, counting its `getConnection` calls in `calls`.
  Calls `on-connect`, when given, with the call's number before connecting."
  [product calls on-connect]
  (reify DataSource
    (getConnection [_]
      (let [n (swap! calls inc)]
        (when on-connect
          (on-connect n)))
      (reify Connection
        (getMetaData [_] (reify DatabaseMetaData (getDatabaseProductName [_] product)))
        (close [_])))))

(defn- do-with-product-app-db
  "Bind an application DB of `db-type` whose connections report `product`, and call `f` with a function returning
  how many connections it has opened.
  Calls `on-connect`, when given, with the call's number before connecting."
  [db-type product on-connect f]
  (let [calls (atom 0)]
    (mdb.connection/with-application-db
      (mdb.connection/application-db db-type (product-data-source product calls on-connect))
      (f #(deref calls)))))

(deftest mariadb?-test
  (testing "a :mysql application DB reads the product name once"
    (doseq [[product expected] {"MariaDB" true, "MySQL" false}]
      (do-with-product-app-db
       :mysql product nil
       (fn [calls]
         (is (= {:answers [expected expected], :calls 1}
                {:answers [(mdb.connection/mariadb?) (mdb.connection/mariadb?)], :calls (calls)}))))))
  (testing "a failed read is not cached, so the next call tries again"
    (do-with-product-app-db
     :mysql "MariaDB" #(when (= 1 %) (throw (SQLException. "unreachable")))
     (fn [calls]
       (is (thrown? SQLException (mdb.connection/mariadb?)))
       (is (true? (mdb.connection/mariadb?)))
       (is (= 2 (calls))))))
  (testing "other application DB types are never MariaDB, and never connect"
    (do-with-product-app-db
     :h2 "MariaDB" nil
     (fn [calls]
       (is (= {:answer false, :calls 0}
              {:answer (mdb.connection/mariadb?), :calls (calls)})))))
  (testing "reads the product name under the lock, so concurrent first callers share one read"
    (let [held?             (atom nil)
          record-lock-held! (fn [_]
                              (reset! held? (Thread/holdsLock (:mariadb? (mdb.connection/current-application-db)))))]
      (do-with-product-app-db
       :mysql "MariaDB" record-lock-held!
       (fn [_]
         (mdb.connection/mariadb?)
         (is (true? @held?)))))))

(deftest record-mariadb!-test
  (testing "a recorded answer is used without connecting"
    (do-with-product-app-db
     :mysql "MySQL" nil
     (fn [calls]
       (mdb.connection/record-mariadb! true)
       (is (= {:answer true, :calls 0}
              {:answer (mdb.connection/mariadb?), :calls (calls)})))))
  (testing "an answer already read is kept"
    (do-with-product-app-db
     :mysql "MySQL" nil
     (fn [_calls]
       (mdb.connection/mariadb?)
       (mdb.connection/record-mariadb! true)
       (is (false? (mdb.connection/mariadb?))))))
  (testing "a recorded answer is ignored for types other than :mysql"
    (do-with-product-app-db
     :h2 "MariaDB" nil
     (fn [_calls]
       (mdb.connection/record-mariadb! true)
       (is (false? (mdb.connection/mariadb?)))))))

(defn- query-string
  "The one string that `sql` returns on `conn`."
  [^Connection conn ^String sql]
  (with-open [stmt (.createStatement conn)
              rs   (.executeQuery stmt sql)]
    (.next rs)
    (.getString rs 1)))

(deftest savepoint-while-another-thread-queries-test
  (testing "threads that share a transaction's connection each get the reply to their own statement"
    (when (= :mysql (mdb.connection/db-type))
      (let [result (future
                     (t2/with-transaction [conn]
                       (let [slow-query (future (query-string conn "SELECT 'slow', SLEEP(0.5)"))]
                         ;; let the slow query start
                         (Thread/sleep 200)
                         (let [nested (t2/with-transaction [nested-conn conn]
                                        (query-string nested-conn "SELECT 'nested'"))]
                           [@slow-query nested]))))]
        (is (= ["slow" "nested"]
               (deref result 10000 :timed-out)))
        (future-cancel result)))))

(deftest stale-savepoint-does-not-roll-back-a-later-one-test
  (testing "a scope that outlives its transaction can't roll back the writes of the next one on the same connection"
    (when (= :mysql (mdb.connection/db-type))
      (t2/with-connection [conn]
        (let [stale-savepoint (t2/with-transaction [_ conn]
                                (#'mdb.connection/create-savepoint! conn))
              email           (mt/random-email)]
          (t2/with-transaction [_ conn {:rollback-only true}]
            (#'mdb.connection/create-savepoint! conn)
            (t2/insert! :conn conn :model/User {:email email, :password "password"})
            (is (thrown-with-msg? SQLException #"SAVEPOINT .* does not exist"
                                  (#'mdb.connection/rollback-savepoint! conn stale-savepoint)))
            (is (true? (t2/exists? :conn conn :model/User :email email)))))))))

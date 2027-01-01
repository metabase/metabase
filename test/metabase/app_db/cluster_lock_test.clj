(ns metabase.app-db.cluster-lock-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [metabase.app-db.cluster-lock :as sut]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.transient-error :as transient-error]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection SQLException)
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest lock-wait-timed-out?-test
  (testing "MySQL's ER_LOCK_WAIT_TIMEOUT decides whether we fall back to an in-band insert"
    (let [timed-out (SQLException. "Lock wait timeout exceeded; try restarting transaction" "HY000" 1205)
          other     (SQLException. "You have an error in your SQL syntax" "42000" 1064)]
      (testing "recognised on its own"
        (is (#'sut/lock-wait-timed-out? timed-out)))
      (testing "and through a cause chain, which is how it usually arrives"
        (is (#'sut/lock-wait-timed-out? (ex-info "wrapped" {} timed-out))))
      (testing "any other error still propagates"
        (is (not (#'sut/lock-wait-timed-out? other)))
        (is (not (#'sut/lock-wait-timed-out? (ex-info "wrapped" {} other))))))))

(defn- deadlock-exception
  "Build a deadlock SQLException for the current appdb type. Mirrors the codes in
  [[metabase.app-db.transient-error]] so the test exercises the real db-type path."
  []
  (case (mdb/db-type)
    :postgres (SQLException. "deadlock detected" "40P01")
    :mysql    (SQLException. "Deadlock found when trying to get lock; try restarting transaction" "40001" 1213)
    :h2       (SQLException. "Deadlock" "40001" 40001)))

(deftest retry-if-error?-test
  (testing "transient deadlocks retry only when :retry-transient? is opted in"
    ;; opted out (default) — a multi-master deadlock is NOT retried (preserves behavior for callers whose
    ;; locked body has side effects outside the appdb tx, which aren't safe to re-run)
    (is (not (#'sut/retry-if-error? true false (deadlock-exception))))
    ;; opted in (stats updates) — retried so the write survives the Galera/multi-master commit conflict
    (is (#'sut/retry-if-error? true true (deadlock-exception)))
    (testing "even when wrapped in the rollback wrapper the driver adds"
      (is (#'sut/retry-if-error? true true (ex-info "Error rolling back after previous error" {} (deadlock-exception))))))
  (testing "non-transient errors are never retried, regardless of :retry-transient?"
    (is (not (#'sut/retry-if-error? true true (ex-info "Bad Error" {}))))
    (is (not (#'sut/retry-if-error? true false (ex-info "Bad Error" {}))))))

(deftest retry-if-error?-before-acquisition-test
  (let [duplicate (java.sql.SQLIntegrityConstraintViolationException. "Duplicate entry" "23000" 1062)]
    (testing "a duplicate row is retried while acquiring the lock, when only the lock row can be the duplicate"
      (is (#'sut/retry-if-error? false false duplicate)))
    (testing "but not once the lock is held, when it comes from the body"
      (is (not (#'sut/retry-if-error? true false duplicate)))
      (is (not (#'sut/retry-if-error? true true duplicate))))))

(deftest retry-transient-end-to-end-test
  ;; h2 takes an in-process lock and bypasses the retry path entirely, so this only exercises real row locks.
  (when (not= (mdb/db-type) :h2)
    (let [retry-cfg {:delay-ms 1 :max-retries 3}]
      (testing ":retry-transient? true re-runs the locked body after a transient deadlock"
        (let [attempts (atom 0)
              result   (sut/with-cluster-lock {:lock ::retry-transient-test
                                               :retry-transient? true
                                               :retry-config retry-cfg}
                         (when (= 1 (swap! attempts inc))
                           (throw (deadlock-exception)))
                         :ok)]
          (is (= :ok result))
          (is (= 2 @attempts))))
      (testing "without :retry-transient? the same deadlock is not retried and propagates"
        (let [attempts (atom 0)
              ;; toucan2 wraps a body exception thrown inside the tx in an ExceptionInfo, so the deadlock
              ;; surfaces as that wrapper rather than a bare SQLException — but the SQLException is still in
              ;; its cause chain.
              e (is (thrown? Throwable
                             (sut/with-cluster-lock {:lock ::retry-transient-test
                                                     :retry-config retry-cfg}
                               (swap! attempts inc)
                               (throw (deadlock-exception)))))]
          ;; it's a genuine transient error; it propagated unretried only because we didn't opt in.
          (is (transient-error/transient-error? (mdb/db-type) e))
          (is (= 1 @attempts)))))))

(deftest with-cluster-locking-test
  (testing "works when used non-concurrently"
    (is (nil? (sut/with-cluster-lock ::test-lock (Thread/sleep 1)))))
  (when (not= (mdb/db-type) :h2)
    (testing "cluster locking test error if lock is not released"
      (let [fin-chan (a/chan)
            ready-chan (a/chan)]
        (future (sut/with-cluster-lock ::test-lock (a/>!! ready-chan :ready) (a/<!! fin-chan)))
        (a/<!! ready-chan) ;; make sure the future above starts
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Failed to obtain cluster lock"
             (sut/with-cluster-lock ::test-lock (Thread/sleep 1))))
        (a/>!! fin-chan :done)))
    (testing "cluster no retry on other error"
      (let [fin-chan (a/chan)]
        (future (sut/with-cluster-lock ::test-lock (a/<!! fin-chan)))
        (future (Thread/sleep 500) (a/>!! fin-chan :done))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"Bad Error"
             (sut/with-cluster-lock ::test-lock (throw (ex-info "Bad Error" {})))))))
    (testing "cluster locking test no error if lock is released"
      (let [fin-chan (a/chan)]
        (future (sut/with-cluster-lock ::test-lock (a/<!! fin-chan)))
        (future (Thread/sleep 500) (a/>!! fin-chan :done))
        (is (nil? (sut/with-cluster-lock ::test-lock (Thread/sleep 1))))))))

(defn- do-with-lock-opts
  "Route on the test-only :detached? key so every helper call site can exercise either entry point."
  [lock-opts thunk]
  (if (:detached? lock-opts)
    (sut/do-with-detached-cluster-lock (dissoc lock-opts :detached?) thunk)
    (sut/do-with-cluster-lock lock-opts thunk)))

(defn- run-with-lock
  "Run `thunk` with the given lock opts on a future. Returns a map of
  `{:entered, :release, :done}` latches/promise the caller can use to
  coordinate with the running future."
  [lock-opts]
  (let [entered (CountDownLatch. 1)
        release (CountDownLatch. 1)
        done    (promise)]
    (future
      (try
        (do-with-lock-opts lock-opts
                           (fn []
                             (.countDown entered)
                             (.await release)))
        (deliver done :ok)
        (catch Throwable e
          (deliver done [:err (ex-message e)]))))
    {:entered entered :release release :done done}))

(defn- acquirable-within?
  "Returns true if `lock-opts` can be acquired within `timeout-ms` milliseconds."
  [lock-opts timeout-ms]
  (let [entered  (promise)
        acquired (future
                   (try
                     (do-with-lock-opts lock-opts (fn [] (deliver entered :yes)))
                     (catch Throwable _
                       (deliver entered :err))))
        result   (deref entered timeout-ms :timeout)]
    (future-cancel acquired)
    (= result :yes)))

(deftest share-exclusive-mode-test
  ;; h2 uses in-process ReentrantReadWriteLock; everything else uses real row locks.
  ;; Warm up the row first so we're not racing on the initial INSERT.
  (sut/with-cluster-lock ::rw-test :warm)
  (testing "two :share holders run concurrently"
    (let [a (run-with-lock {:lock ::rw-test :mode :share})
          b (run-with-lock {:lock ::rw-test :mode :share})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (.await ^CountDownLatch (:entered b) 3 TimeUnit/SECONDS))
      (.countDown ^CountDownLatch (:release a))
      (.countDown ^CountDownLatch (:release b))
      (is (= :ok (deref (:done a) 3000 :timeout)))
      (is (= :ok (deref (:done b) 3000 :timeout)))))
  (testing ":share blocks :exclusive while held"
    (let [a (run-with-lock {:lock ::rw-test :mode :share})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (false? (acquirable-within? {:lock ::rw-test :mode :exclusive} 500)))
      (.countDown ^CountDownLatch (:release a))
      (is (= :ok (deref (:done a) 3000 :timeout)))
      ;; After release, exclusive should be able to enter.
      (is (true? (acquirable-within? {:lock ::rw-test :mode :exclusive} 3000)))))
  (testing ":exclusive blocks :share while held"
    (let [a (run-with-lock {:lock ::rw-test :mode :exclusive})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (false? (acquirable-within? {:lock ::rw-test :mode :share} 500)))
      (.countDown ^CountDownLatch (:release a))
      (is (= :ok (deref (:done a) 3000 :timeout)))
      (is (true? (acquirable-within? {:lock ::rw-test :mode :share} 3000))))))

(deftest intent-lock-multi-test
  ;; Warm both leaves so we're not racing on initial INSERTs.
  (sut/with-cluster-lock {:locks [{:lock ::intent-root :mode :share}
                                  {:lock ::intent-leaf-1 :mode :exclusive}]}
    :warm-1)
  (sut/with-cluster-lock {:locks [{:lock ::intent-root :mode :share}
                                  {:lock ::intent-leaf-2 :mode :exclusive}]}
    :warm-2)
  (testing "shared-on-root + exclusive-on-leaf: different leaves run in parallel"
    (let [a (run-with-lock {:locks [{:lock ::intent-root :mode :share}
                                    {:lock ::intent-leaf-1 :mode :exclusive}]})
          b (run-with-lock {:locks [{:lock ::intent-root :mode :share}
                                    {:lock ::intent-leaf-2 :mode :exclusive}]})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (.await ^CountDownLatch (:entered b) 3 TimeUnit/SECONDS))
      (.countDown ^CountDownLatch (:release a))
      (.countDown ^CountDownLatch (:release b))
      (is (= :ok (deref (:done a) 3000 :timeout)))
      (is (= :ok (deref (:done b) 3000 :timeout)))))
  (testing "shared-on-root + exclusive-on-leaf: same leaf serializes"
    (let [a (run-with-lock {:locks [{:lock ::intent-root :mode :share}
                                    {:lock ::intent-leaf-1 :mode :exclusive}]})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (false? (acquirable-within? {:locks [{:lock ::intent-root :mode :share}
                                               {:lock ::intent-leaf-1 :mode :exclusive}]}
                                      500)))
      (.countDown ^CountDownLatch (:release a))
      (is (= :ok (deref (:done a) 3000 :timeout)))))
  (testing "exclusive-on-root (global) blocks any shared-on-root db-scoped writer"
    (let [a (run-with-lock {:lock ::intent-root :mode :exclusive})]
      (is (.await ^CountDownLatch (:entered a) 3 TimeUnit/SECONDS))
      (is (false? (acquirable-within? {:locks [{:lock ::intent-root :mode :share}
                                               {:lock ::intent-leaf-1 :mode :exclusive}]}
                                      500)))
      (.countDown ^CountDownLatch (:release a))
      (is (= :ok (deref (:done a) 3000 :timeout))))))

(deftest concurrent-lock-creation-race-test
  (testing "Two threads racing to create the same lock for the first time"
    ;; h2 is not race-proof, but it is also not cross-process
    (when (not= (mdb/db-type) :h2)
      ;; Ensure that we are creating the lock for the first time
      (t2/delete! :metabase_cluster_lock :lock_name (u/qualified-name ::race-test-lock))
      (let [results   (atom [])
            result!   (partial swap! results conj)
            thread!   (fn [id ^CountDownLatch start-latch ^CountDownLatch end-latch thunk]
                        (future
                          (try
                            (sut/with-cluster-lock ::race-test-lock
                              (try
                                (.countDown start-latch)
                                (thunk)
                                (result! [id :done])
                                (catch Exception e
                                  (result! [id :failed (:reason (ex-data e) :unknown)]))))
                            (catch Exception e
                              (result! [:a :locking-failed e]))
                            (finally
                              (.countDown end-latch)))))
            a-started (CountDownLatch. 1)
            b-started (CountDownLatch. 1)
            a-ended   (CountDownLatch. 1)
            b-ended   (CountDownLatch. 1)]
        (thread! :a a-started a-ended
                 #(when-not (.await b-started 1 TimeUnit/SECONDS)
                    (throw (ex-info "B did not start while A was still running" {:reason :timeout}))))
        (.await a-started)
        (thread! :b b-started b-ended
                 #(.await a-ended))
        (.await b-ended)
        (is (= [[:a :failed :timeout]
                [:b :done]]
               @results))))))

(deftest fall-back-in-band?-test
  (testing "the out-of-band insert retries on the caller's connection when"
    (testing "the pool cannot provide a second connection"
      (is (#'sut/fall-back-in-band? (ex-info "checkout timed out" {::sut/checkout-failed true}))))
    (testing "the dedicated connection timed out on a row lock"
      (is (#'sut/fall-back-in-band?
           (SQLException. "Lock wait timeout exceeded; try restarting transaction" "HY000" 1205)))))
  (testing "other errors still propagate"
    (is (not (#'sut/fall-back-in-band?
              (SQLException. "You have an error in your SQL syntax" "42000" 1064))))))

(deftest checkout-connection!-tags-pool-failures-test
  (testing "a failed checkout produces an error that triggers the fallback"
    (let [exhausted-pool (reify javax.sql.DataSource
                           (getConnection [_]
                             (throw (SQLException. "An attempt by a client to checkout a Connection has timed out."))))]
      (mdb/with-application-db exhausted-pool
        (is (#'sut/fall-back-in-band? (try
                                        (#'sut/checkout-connection!)
                                        (catch Exception e e))))))))

(deftest checkout-failure-still-acquires-a-first-time-lock-test
  (testing "a first-time lock is acquired even when the pool cannot provide a second connection"
    ;; H2 takes an in-process lock and never writes a row.
    (when (not= (mdb/db-type) :h2)
      (let [lock-name (u/qualified-name ::checkout-failure-lock)]
        (t2/delete! :metabase_cluster_lock :lock_name lock-name)
        (mt/with-dynamic-fn-redefs [sut/checkout-connection!
                                    (fn [] (throw (ex-info "checkout timed out" {::sut/checkout-failed true})))]
          ;; An ambient transaction is what sends the insert out of band in the first place.
          (t2/with-transaction [_conn]
            (is (= :ok (sut/with-cluster-lock ::checkout-failure-lock :ok)))
            (is (t2/exists? :metabase_cluster_lock :lock_name lock-name))))))))

(deftest out-of-band-insert-commits-without-help-from-the-pool-test
  (testing "the lock row outlives the caller's rollback even when the dedicated connection arrives in a transaction"
    ;; H2 takes an in-process lock and never writes a row.
    (when (not= (mdb/db-type) :h2)
      (let [lock-name (u/qualified-name ::autocommit-off-lock)]
        (t2/delete! :metabase_cluster_lock :lock_name lock-name)
        (mt/with-dynamic-fn-redefs [sut/checkout-connection!
                                    (fn []
                                      (doto (.getConnection (mdb/data-source))
                                        (.setAutoCommit false)))]
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (is (= :ok (sut/with-cluster-lock ::autocommit-off-lock :ok)))))
        (is (t2/exists? :metabase_cluster_lock :lock_name lock-name)
            "the dedicated connection committed it, so the caller's rollback cannot take it away")))))

(deftest detached-lock-basic-test
  (testing "returns the body's value and works non-concurrently"
    (is (= :ok (sut/with-detached-cluster-lock {:lock ::detached-basic} :ok)))))

(deftest reports-body-duration-test
  (let [body-logs (fn [thunk]
                    (mt/with-log-messages-for-level [messages [metabase.app-db.cluster-lock :debug]]
                      (thunk)
                      (into [] (keep (fn [{:keys [level message]}]
                                       (when-let [[_ lock-names suffix] (re-find #"^Cluster lock (.*): body ran for [^,]* \(\d+ ms\)(.*)$" message)]
                                         [level lock-names suffix])))
                            (messages))))]
    (testing "the log level rises with the time the body ran"
      (are [body-ms level] (= [[level "test/a, test/b" ""]]
                              (body-logs #(#'sut/report-body! ["test/a" "test/b"] false body-ms)))
        999   :debug
        1000  :info
        9999  :info
        10000 :warn))
    (testing "the message has the exact milliseconds next to the rounded duration"
      (mt/with-log-messages-for-level [messages [metabase.app-db.cluster-lock :warn]]
        (#'sut/report-body! ["test/a"] false 72345.6)
        (is (= ["Cluster lock test/a: body ran for 1.2 mins (72345 ms)"]
               (map :message (messages))))))
    (doseq [[macro-name hold! suffix]
            [["with-cluster-lock" #(sut/with-cluster-lock ::reported (%)) ""]
             ["with-detached-cluster-lock" #(sut/with-detached-cluster-lock {:lock ::reported} (%))
              ;; the h2 in-process lock uses no connection
              (if (= (mdb/db-type) :h2) "" ", with the lock on its own connection")]]
            :let [expected [[:debug "metabase.app-db.cluster-lock-test/reported" suffix]]]]
      (mt/with-prometheus-system! [_ system]
        (testing (str macro-name " reports its body when it returns and when it throws")
          (is (= expected (body-logs #(hold! (constantly :ok)))))
          (is (= expected (body-logs #(is (thrown-with-msg? Exception #"boom"
                                                            (hold! (fn [] (throw (ex-info "boom" {})))))))))
          (is (== 2 (:count (mt/metric-value system :metabase-app-db/cluster-lock-body-ms)))))))))

(deftest detached-lock-body-commits-incrementally-test
  (let [email (mt/random-email)]
    (try
      (testing "body work commits as it goes and survives a later throw in the body"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                              (sut/with-detached-cluster-lock {:lock ::detached-commit}
                                (t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email email))
                                (throw (ex-info "boom" {})))))
        (is (t2/exists? :model/User :email email)))
      (finally
        (t2/delete! :model/User :email email)))))

(deftest detached-lock-reentry-throws-test
  (testing "re-acquiring a held detached lock throws instead of self-deadlocking"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already held detached"
                          (sut/with-detached-cluster-lock {:lock ::detached-reentry}
                            (sut/with-detached-cluster-lock {:lock ::detached-reentry}
                              :nope)))))
  ;; the transactional-path guard lives in the row-lock impl; h2 takes its in-process reentrant lock
  (when (not= (mdb/db-type) :h2)
    (testing "a transactional acquisition of a lock this scope holds detached also throws"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already held detached"
                            (sut/with-detached-cluster-lock {:lock ::detached-reentry}
                              (sut/with-cluster-lock ::detached-reentry
                                :nope)))))
    (testing "taking a different lock inside a detached body works normally"
      (is (= :ok (sut/with-detached-cluster-lock {:lock ::detached-reentry}
                   (sut/with-cluster-lock ::detached-reentry-other
                     :ok)))))))

(deftest detached-lock-mutual-exclusion-test
  ;; h2 uses the in-process rw-lock path; real row-lock semantics only.
  (when (not= (mdb/db-type) :h2)
    ;; warm up the row first so we're not racing on the initial INSERT
    (sut/with-detached-cluster-lock {:lock ::detached-mutex} :warm)
    (let [held (run-with-lock {:lock ::detached-mutex :detached? true})]
      (is (.await ^CountDownLatch (:entered held) 3 TimeUnit/SECONDS))
      (testing "a detached holder blocks another detached acquirer"
        (is (not (acquirable-within? {:lock ::detached-mutex :detached? true
                                      :timeout-seconds 1 :retry-config {:max-retries 0}}
                                     3000))))
      (testing "a detached holder blocks a transactional acquirer"
        (is (not (acquirable-within? {:lock ::detached-mutex
                                      :timeout-seconds 1 :retry-config {:max-retries 0}}
                                     3000))))
      (.countDown ^CountDownLatch (:release held))
      (is (= :ok (deref (:done held) 3000 :timeout)))
      (testing "released once the body completes"
        (is (acquirable-within? {:lock ::detached-mutex :detached? true} 3000))))))

(defn- query-canceled-exception
  "Build a query-canceled SQLException for the current appdb type. Mirrors the codes in
  [[metabase.app-db.query-cancelation]] so the test exercises the real db-type path."
  []
  (case (mdb/db-type)
    :postgres (SQLException. "ERROR: canceling statement due to user request" "57014")
    :mysql    (SQLException. "Statement cancelled due to timeout or client request" "70100" 1317)))

(defn- attempts-and-error
  "Runs `thunk` as the body of a cluster lock. Returns how many times it ran and the error it ended with."
  [lock-name thunk]
  (let [attempts (atom 0)
        error    (try
                   (sut/with-cluster-lock {:lock lock-name, :retry-config {:max-retries 2, :delay-ms 1}}
                     (swap! attempts inc)
                     (thunk))
                   nil
                   (catch Throwable e
                     e))]
    {:attempts @attempts, :error error}))

(deftest lock-body-error-not-retried-test
  (testing "an error of the body doesn't re-run it, and isn't reported as a failure to obtain the lock"
    (let [existing (t2/select-one-fn :email :model/User)
          insert!  #(t2/insert! :model/User (assoc (mt/with-temp-defaults :model/User) :email %))]
      (doseq [[description lock-name thunk]
              (cond-> [["a duplicate key" ::body-duplicate-key #(insert! existing)]
                       ["a foreign key violation" ::body-foreign-key
                        #(t2/insert! :model/PermissionsGroupMembership {:user_id Integer/MAX_VALUE, :group_id Integer/MAX_VALUE})]]
                ;; h2 takes an in-process lock, with no retries
                (not= (mdb/db-type) :h2)
                (conj ["a canceled query" ::body-canceled-query #(throw (query-canceled-exception))]))]
        (testing description
          (let [{:keys [attempts error]} (attempts-and-error lock-name thunk)]
            (is (= 1 attempts))
            (is (some? error))
            (is (not (re-find #"Failed to obtain cluster lock" (str (ex-message error)))))))))))

(deftest nested-lock-timeout-not-retried-test
  (testing "a body that can't obtain another lock isn't re-run, and the error names the lock it couldn't obtain"
    (when (not= (mdb/db-type) :h2)
      (sut/with-cluster-lock ::nested-inner :warm)
      (let [held (run-with-lock {:lock ::nested-inner})]
        (try
          (is (.await ^CountDownLatch (:entered held) 3 TimeUnit/SECONDS))
          (let [{:keys [attempts error]} (attempts-and-error
                                          ::nested-outer
                                          #(sut/with-cluster-lock {:lock ::nested-inner, :retry-config {:max-retries 0}}
                                             :nope))]
            (is (= 1 attempts))
            (is (some #(= ["metabase.app-db.cluster-lock-test/nested-inner"] (:lock-names (ex-data %)))
                      (take-while some? (iterate ex-cause error)))))
          (finally
            (.countDown ^CountDownLatch (:release held))))))))

(deftest detached-lock-body-error-not-retried-test
  ;; h2 takes an in-process lock and bypasses the retry path entirely, so this only exercises real row locks.
  (when (not= (mdb/db-type) :h2)
    ;; warm up the row first so we're not racing on the initial INSERT
    (sut/with-detached-cluster-lock {:lock ::detached-body-error} :warm)
    (let [attempts (atom 0)
          e        (is (thrown? Throwable
                                (sut/with-detached-cluster-lock {:lock ::detached-body-error
                                                                 :retry-config {:max-retries 2 :delay-ms 1}}
                                  (swap! attempts inc)
                                  (throw (query-canceled-exception)))))]
      (testing "an acquisition-retryable error raised by the body must not re-run the body: its work commits
                incrementally, so a re-run double-applies it"
        (is (= 1 @attempts)))
      (testing "a body error must not be rewrapped as an acquisition failure — the lock WAS obtained"
        (is (not (re-find #"Failed to obtain cluster lock" (str (ex-message e)))))))))

(deftest detached-lock-nested-lock-timeout-not-retried-test
  ;; The audit-pipeline shape: a detached body that takes another cluster lock inside (serdes takes the
  ;; permissions lock when inserting a Database). When the inner acquisition times out, the canceled
  ;; SELECT stays in the cause chain of the inner "Failed to obtain cluster lock" wrapper, so the outer
  ;; machinery must not read it as a failure to acquire the OUTER lock: re-running the body would
  ;; double-apply its committed work, and attributing the error to the outer lock makes callers that
  ;; treat outer-lock contention as benign (ensure-audit-db-installed!) swallow a genuine body failure.
  (when (not= (mdb/db-type) :h2)
    (sut/with-cluster-lock ::nested-timeout-inner :warm)
    (sut/with-detached-cluster-lock {:lock ::nested-timeout-outer} :warm)
    (let [held (run-with-lock {:lock ::nested-timeout-inner})]
      (try
        (is (.await ^CountDownLatch (:entered held) 3 TimeUnit/SECONDS))
        (let [attempts (atom 0)
              e        (is (thrown? Throwable
                                    (sut/with-detached-cluster-lock {:lock ::nested-timeout-outer
                                                                     :retry-config {:max-retries 2 :delay-ms 1}}
                                      (swap! attempts inc)
                                      (sut/with-cluster-lock {:lock ::nested-timeout-inner
                                                              :timeout-seconds 1 :retry-config {:max-retries 0}}
                                        :never))))]
          (testing "the incrementally-committing outer body must run exactly once"
            (is (= 1 @attempts)))
          (testing "the failure must not be attributed to the outer lock the body already holds"
            (is (not= [(u/qualified-name ::nested-timeout-outer)]
                      (:lock-names (ex-data e))))))
        (finally
          (.countDown ^CountDownLatch (:release held))
          (is (= :ok (deref (:done held) 3000 :timeout))))))))

(deftest detached-lock-released-after-body-throw-test
  ;; The throw path has no explicit rollback: it relies on with-open closing the dedicated
  ;; connection and the pool rolling back the unresolved transaction on check-in. If that ever
  ;; stopped happening (pool swap or misconfiguration), a boot-time audit failure would leave the
  ;; row lock held until the connection ages out, silently stalling other nodes' boots — the class
  ;; of bug the detached lock exists to fix. Release after *normal* completion is covered by
  ;; detached-lock-mutual-exclusion-test; this pins the throw path.
  (when (not= (mdb/db-type) :h2)
    ;; warm up the row first so we're not racing on the initial INSERT
    (sut/with-detached-cluster-lock {:lock ::detached-throw-release} :warm)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (sut/with-detached-cluster-lock {:lock ::detached-throw-release}
                            (throw (ex-info "boom" {})))))
    (testing "the row lock is released once the throwing body's connection is checked back in"
      (is (acquirable-within? {:lock ::detached-throw-release :detached? true
                               :timeout-seconds 1 :retry-config {:max-retries 0}}
                              3000))
      (is (acquirable-within? {:lock ::detached-throw-release
                               :timeout-seconds 1 :retry-config {:max-retries 0}}
                              3000)))))

(deftest detached-lock-outlives-idle-in-transaction-timeout-test
  ;; The lock's transaction sits idle for the whole body. A server `idle_in_transaction_session_timeout` shorter than
  ;; the body would end the session, release the lock to another node, and make the final commit throw.
  (when (= (mdb/db-type) :postgres)
    (testing "a detached lock holds through a body longer than the server's idle-in-transaction timeout"
      (let [acquire! (mt/original-fn #'sut/acquire-lock-row!)]
        ;; stands in for the server setting; SET LOCAL ends with the transaction, so the pooled connection keeps its own
        (mt/with-dynamic-fn-redefs [sut/acquire-lock-row! (fn [conn lock-name-str timeout mode ambient-transaction?]
                                                            (with-open [stmt (.createStatement ^Connection conn)]
                                                              (.execute stmt "SET LOCAL idle_in_transaction_session_timeout = '1s'"))
                                                            (acquire! conn lock-name-str timeout mode ambient-transaction?))]
          (is (= :done (sut/with-detached-cluster-lock {:lock ::detached-idle-timeout}
                         (Thread/sleep 2500)
                         :done))))))))

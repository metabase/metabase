(ns metabase.search.deadline-test
  (:require
   [clojure.test :refer :all]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.settings :as search.settings]
   [metabase.test :as mt]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.log.capture :as log.capture]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(defn- identity-key []
  ;; Production application-db IDs are positive; keep synthetic runs in a disjoint numeric range. A random ID keeps
  ;; parallel tests apart without shared state.
  {:app-db-id (- (inc (rand-int Integer/MAX_VALUE))), :engine "appdb"})

(defn- result-or-error-type
  "The result of `thunk`, or the `:type` of the exception it throws."
  [thunk]
  (try
    (thunk)
    (catch Exception e
      (:type (ex-data e)))))

(defn- capture-timers
  "A replacement for `schedule!` that adds each callback to `callbacks`, for the test to call.
  The first is the timeout."
  [callbacks]
  (fn [_ms f]
    (swap! callbacks conj f)
    nil))

(deftest ^:parallel synchronous-run-and-disabled-deadline-test
  (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 0)]
    (let [options jdbc.options/*options*
          thread  (Thread/currentThread)]
      (is (= :result
             (search.deadline/do-with-run (identity-key)
                                          (fn []
                                            (is (identical? thread (Thread/currentThread)))
                                            (is (= options jdbc.options/*options*))
                                            (is (false? (search.deadline/timed-out?)))
                                            :result)))))))

(deftest ^:parallel statement-budget-follows-run-limit-test
  (doseq [[minutes prior expected] [[30 0 1800] [30 7 7] [0 0 0] [0 7 7]]]
    (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly minutes)]
      (binding [jdbc.options/*options* {:timeout prior}]
        (is (= expected (search.deadline/do-with-run (identity-key) #(:timeout jdbc.options/*options*))))))))

(deftest ^:parallel completion-cancels-late-interruption-test
  (let [callbacks (atom [])]
    (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                search.deadline/schedule! (capture-timers callbacks)]
      (is (= :finished (search.deadline/do-with-run (identity-key) (constantly :finished)))))
    (doseq [callback @callbacks] (callback))
    (is (false? (.isInterrupted (Thread/currentThread))))))

(deftest ^:parallel timer-interrupts-worker-and-releases-local-slot-test
  (let [identity     (identity-key)
        schedule     (dynamic-redefs/original-fn #'search.deadline/schedule!)
        interrupted? (atom false)]
    (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                search.deadline/interrupt-worker? (constantly true)
                                search.deadline/report! (fn [& _])
                                search.deadline/schedule! (fn [ms f] (schedule (if (= ms 3600000) 50 1000) f))]
      (is (= ::search.deadline/exceeded
             (result-or-error-type
              #(search.deadline/do-with-run identity (fn []
                                                       (try
                                                         (.await (CountDownLatch. 1) 5 TimeUnit/SECONDS)
                                                         (catch InterruptedException e
                                                           (reset! interrupted? true)
                                                           (throw e))))))))
      (is (true? @interrupted?) "the timer interrupted the worker, rather than the wait running out")
      (is (false? (.isInterrupted (Thread/currentThread))))
      (is (= :next (search.deadline/do-with-run identity (constantly :next)))))))

(deftest ^:parallel deadline-does-not-interrupt-an-h2-worker-test
  (testing "an interrupt can close the H2 file, so the run ends at its next deadline check instead"
    (let [callbacks (atom [])
          events    (atom [])]
      (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                  mdb/db-type        (constantly :h2)
                                  search.deadline/report!   (fn [_ event] (swap! events conj event))
                                  search.deadline/schedule! (capture-timers callbacks)]
        (is (= ::search.deadline/exceeded
               (result-or-error-type
                #(search.deadline/do-with-run (identity-key)
                                              (fn []
                                                ((first @callbacks))
                                                (is (false? (.isInterrupted (Thread/currentThread))))
                                                (search.deadline/check!))))))
        (is (= [:timeout] @events))))))

(deftest ^:parallel deadline-check-error-is-not-wrapped-test
  (testing "the error of a deadline check is rethrown as it is, and any other error becomes its cause"
    (doseq [[label fail cause] [["a check" search.deadline/check! nil]
                                ["other"   #(throw (ex-info "Boom" {})) "Boom"]]]
      (testing label
        (let [callbacks (atom [])]
          (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                      search.deadline/interrupt-worker? (constantly false)
                                      search.deadline/report! (fn [& _])
                                      search.deadline/schedule! (capture-timers callbacks)]
            (let [e (try
                      (search.deadline/do-with-run (identity-key) (fn [] ((first @callbacks)) (fail)))
                      (catch Exception e e))]
              (is (= [::search.deadline/exceeded cause]
                     [(:type (ex-data e)) (some-> (ex-cause e) ex-message)])))))))))

(deftest ^:parallel h2-run-keeps-an-interrupt-from-elsewhere-test
  (let [callbacks (atom [])]
    (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                mdb/db-type (constantly :h2)
                                search.deadline/report! (fn [& _])
                                search.deadline/schedule! (capture-timers callbacks)]
      (try
        (search.deadline/do-with-run (identity-key) (fn []
                                                      ((first @callbacks))
                                                      (.interrupt (Thread/currentThread))
                                                      (search.deadline/committed!)))
        (is (true? (.isInterrupted (Thread/currentThread))))
        (finally
          (Thread/interrupted))))))

(deftest report-logs-what-to-do-and-counts-the-event-test
  (doseq [[event advice] [[:timeout      #".* raise MB_SEARCH_REINDEX_TIMEOUT_MINUTES\."]
                          [:worker-stuck #".* restart this process\."]]]
    (testing event
      (let [counted (atom [])]
        (mt/with-dynamic-fn-redefs [analytics/inc! (fn [metric labels] (swap! counted conj [metric labels]))]
          (log.capture/with-log-messages-for-level [messages [metabase.search.deadline :error]]
            (#'search.deadline/report! {:identity {:app-db-id 1, :engine "appdb"}, :run-id "run-1"} event)
            (is (=? [{:message advice}] (messages)))))
        (is (= [[:metabase-search/reindex-lease-events {:engine "appdb", :event event}]] @counted))))))

(deftest ^:parallel ignored-interrupt-is-reported-without-replacement-test
  (let [identity (identity-key)
        release  (CountDownLatch. 1)
        stuck    (promise)
        started  (promise)
        schedule (dynamic-redefs/original-fn #'search.deadline/schedule!)]
    (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                search.deadline/report! (fn [_ event]
                                                          (when (= event :worker-stuck)
                                                            (deliver stuck true)))
                                search.deadline/schedule! (fn [ms f] (schedule (if (= ms 3600000) 50 100) f))]
      (let [worker (future
                     (try
                       (search.deadline/do-with-run
                        identity
                        (fn []
                          (deliver started true)
                          (loop []
                            (when-not (try
                                        (.await release 1 TimeUnit/SECONDS)
                                        (catch InterruptedException _ false))
                              (recur)))
                          :ignored-cancellation))
                       (catch Exception e (:type (ex-data e)))))]
        (try
          (is (true? (deref started 5000 false)))
          (is (true? (deref stuck 5000 false)) "stuck reporting does not wait for worker exit")
          (is (= {:acquired? false} (search.deadline/do-with-run identity #(throw (ex-info "must not start" {})))))
          (finally
            (.countDown release)))
        (is (= ::search.deadline/exceeded (deref worker 5000 ::timeout)))
        (is (= :next (search.deadline/do-with-run identity (constantly :next))))))))

(deftest ^:parallel committed-run-outlives-its-deadline-test
  (doseq [[description commit-first?] [["a deadline during cleanup after the commit" true]
                                       ["a deadline between the commit and its record" false]]]
    (testing description
      (let [callbacks (atom [])
            events    (atom [])]
        (mt/with-dynamic-fn-redefs [search.settings/search-reindex-timeout-minutes (constantly 60)
                                    search.deadline/schedule! (capture-timers callbacks)
                                    search.deadline/report!   (fn [_ event] (swap! events conj event))]
          (try
            (is (= :cleaned
                   (search.deadline/do-with-run (identity-key)
                                                (fn []
                                                  (when commit-first? (search.deadline/committed!))
                                                  ((first @callbacks))
                                                  (when-not commit-first? (search.deadline/committed!))
                                                  (search.deadline/check!)
                                                  (is (false? (.isInterrupted (Thread/currentThread))))
                                                  :cleaned))))
            (is (= (if commit-first? [] [:timeout]) @events))
            (finally
              (Thread/interrupted))))))))

(deftest ^:parallel expired-run-rejects-new-work-before-timer-test
  (let [context {:deadline (u/deadline-in 0)
                 :identity (identity-key)
                 :run-id   "expired-test"
                 :state    (atom :running)
                 :worker   (Thread/currentThread)}]
    (mt/with-dynamic-fn-redefs [search.deadline/report! (fn [& _])]
      (binding [search.deadline/*run-context* context]
        (try
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"deadline exceeded" (search.deadline/check!)))
          (is (search.deadline/timed-out?))
          (finally
            (Thread/interrupted)))))))

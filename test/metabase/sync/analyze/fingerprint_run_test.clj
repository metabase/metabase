(ns metabase.sync.analyze.fingerprint-run-test
  (:require
   [clojure.test :refer :all]
   [metabase.sync.analyze.fingerprint-run :as fingerprint-run]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private table
  (t2/instance :model/Table {:id 1 :db_id 7 :name "venues" :schema "PUBLIC"}))

(def ^:private other-table
  (t2/instance :model/Table {:id 2 :db_id 8 :name "venues" :schema "PUBLIC"}))

(defn- call
  [thunk]
  (fingerprint-run/call-with-time-limit :catalog table "The catalog statistics" thunk))

(deftest ^:parallel outside-a-run-nothing-is-turned-off-test
  (testing "outside a run a call that fails is not remembered"
    (is (nil? (call #(throw (ex-info "no catalog" {})))))
    (is (false? (fingerprint-run/off? :catalog 7)))))

(deftest ^:parallel a-call-in-time-gives-its-result-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "the result of a call in time, also a nil one"
       (is (= {:result {:fields {}}} (call (constantly {:fields {}}))))
       (is (= {:result nil} (call (constantly nil)))))
     (is (false? (fingerprint-run/off? :catalog 7))))))

(deftest ^:parallel a-failed-call-is-turned-off-for-its-database-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "a call that throws gives nil"
       (is (nil? (call #(throw (ex-info "no catalog" {}))))))
     (testing "and is turned off for its Database, for its kind only, for the rest of the run"
       (is (true? (fingerprint-run/off? :catalog 7)))
       (is (false? (fingerprint-run/off? :catalog 8)))
       (is (false? (fingerprint-run/off? :better-sample 7)))))))

(deftest a-failed-call-logs-only-the-message-at-warn-test
  (fingerprint-run/do-with-run
   (fn []
     (mt/with-log-messages-for-level [messages [metabase.sync.analyze.fingerprint-run :debug]]
       (call #(throw (ex-info "no catalog" {:values ["a value of the column"]})))
       (let [warnings (filter (comp #{:warn} :level) (messages))]
         (testing "one warning, with the message of the exception and without the exception"
           (is (= 1 (count warnings)))
           (is (re-find #"failed: no catalog" (:message (first warnings))))
           (is (nil? (:e (first warnings)))))
         (testing "the exception, with its data, only at DEBUG"
           (is (= [{:values ["a value of the column"]}]
                  (keep (comp ex-data :e) (filter (comp #{:debug} :level) (messages)))))))))))

(deftest a-slow-call-is-turned-off-test
  (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
    (fingerprint-run/do-with-run
     (fn []
       (let [started (System/nanoTime)]
         (testing "a call that takes longer than the time limit gives nil"
           (is (nil? (call #(do (Thread/sleep 5000) {:fields {}})))))
         (testing "at the time limit"
           (is (< (/ (- (System/nanoTime) started) 1e9) 4)))
         (is (true? (fingerprint-run/off? :catalog 7))))))))

(deftest a-call-that-takes-a-tenth-of-the-limit-is-turned-off-test
  (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
    (fingerprint-run/do-with-run
     (fn []
       (testing "control: a quick call leaves the kind on"
         (is (= {:result {:fields {}}} (call (constantly {:fields {}}))))
         (is (false? (fingerprint-run/off? :catalog 7))))
       (testing "a call that answers in time, but takes more than a tenth of the limit, gives its result"
         (is (= {:result {:fields {}}} (call #(do (Thread/sleep 300) {:fields {}})))))
       (testing "and is turned off for the rest of the run"
         (is (true? (fingerprint-run/off? :catalog 7))))))))

(deftest a-timed-out-call-is-interrupted-test
  (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
    (let [interrupted? (promise)]
      (fingerprint-run/do-with-run
       (fn []
         (is (nil? (call #(try (Thread/sleep 5000) {:fields {}}
                               (catch InterruptedException _ (deliver interrupted? true))))))))
      (testing "the thread of a call that takes longer than the time limit is interrupted"
        (is (true? (deref interrupted? 2000 false)))))))

(deftest ^:parallel errors-are-thrown-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "an Error is a bug, not a failed call: it is thrown"
       (is (thrown-with-msg? AssertionError #"a bug"
                             (call #(throw (AssertionError. "a bug"))))))
     (is (false? (fingerprint-run/off? :catalog 7))))))

(deftest ^:parallel an-interrupt-in-the-call-is-thrown-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "an interrupt inside the call is thrown"
       (is (thrown-with-msg? InterruptedException #"stop"
                             (call #(throw (InterruptedException. "stop"))))))
     (testing "and does not turn the kind off"
       (is (false? (fingerprint-run/off? :catalog 7)))))))

(deftest ^:parallel a-transient-failure-is-turned-off-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "a warehouse that cannot be reached for this optional call gives nil, like any other failure"
       (is (nil? (call #(throw (java.net.ConnectException. "refused"))))))
     (is (true? (fingerprint-run/off? :catalog 7))))))

(deftest ^:parallel give-up!-turns-off-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "a caller turns a kind off itself, for example for an answer of a wrong shape"
       (is (nil? (fingerprint-run/give-up! :catalog other-table "The catalog statistics of venues are odd")))
       (is (true? (fingerprint-run/off? :catalog 8)))
       (is (false? (fingerprint-run/off? :catalog 7)))))))

(deftest ^:parallel a-run-in-a-run-is-the-same-run-test
  (testing "a run started inside a run keeps the outer run's state"
    (fingerprint-run/do-with-run
     (fn []
       (fingerprint-run/do-with-run #(fingerprint-run/give-up! :catalog table "odd"))
       (is (true? (fingerprint-run/off? :catalog 7)))))))

(deftest ^:parallel the-call-sees-the-callers-bindings-test
  (testing "the call runs in another thread, with the bindings of its caller"
    (fingerprint-run/do-with-run
     (fn []
       (fingerprint-run/give-up! :catalog other-table "odd")
       (is (= {:result true} (call #(fingerprint-run/off? :catalog 8))))))))

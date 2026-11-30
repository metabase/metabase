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
  [thunk & {:as opts}]
  (fingerprint-run/call-with-time-limit :catalog table "The catalog statistics" thunk opts))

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

(deftest a-slow-call-is-canceled-and-turned-off-test
  (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
    (fingerprint-run/do-with-run
     (fn []
       (let [canceled? (promise)
             started   (System/nanoTime)]
         (testing "a call that takes longer than the time limit gives nil"
           (is (nil? (call #(do (Thread/sleep 5000) {:fields {}})
                           :on-cancel #(deliver canceled? true)))))
         (testing "at the time limit"
           (is (< (/ (- (System/nanoTime) started) 1e9) 4)))
         (testing "after the call is told to stop"
           (is (true? (deref canceled? 1000 false))))
         (is (true? (fingerprint-run/off? :catalog 7))))))))

(deftest ^:parallel errors-and-transient-failures-are-thrown-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "an Error is a bug, not a failed call: it fails the step"
       (is (thrown-with-msg? AssertionError #"a bug"
                             (call #(throw (AssertionError. "a bug"))))))
     (testing "a warehouse that cannot be reached fails the step, so that the next sync tries again"
       (is (thrown? java.net.ConnectException
                    (call #(throw (java.net.ConnectException. "refused"))))))
     (is (false? (fingerprint-run/off? :catalog 7))))))

(deftest give-up!-turns-off-test
  (fingerprint-run/do-with-run
   (fn []
     (testing "a caller turns a kind off itself, for example for an answer of a wrong shape"
       (is (nil? (fingerprint-run/give-up! :catalog other-table "The catalog statistics of %s are odd" "venues")))
       (is (true? (fingerprint-run/off? :catalog 8)))
       (is (false? (fingerprint-run/off? :catalog 7)))))))

(deftest a-run-in-a-run-is-the-same-run-test
  (testing "a run started inside a run keeps the outer run's state"
    (fingerprint-run/do-with-run
     (fn []
       (fingerprint-run/do-with-run #(fingerprint-run/give-up! :catalog table "odd"))
       (is (true? (fingerprint-run/off? :catalog 7)))))))

(deftest the-call-sees-the-callers-bindings-test
  (testing "the call runs in another thread, with the bindings of its caller"
    (fingerprint-run/do-with-run
     (fn []
       (fingerprint-run/give-up! :catalog other-table "odd")
       (is (= {:result true} (call #(fingerprint-run/off? :catalog 8))))))))

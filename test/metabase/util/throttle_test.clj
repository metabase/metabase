(ns metabase.util.throttle-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.throttle :as u.throttle])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(deftest ^:parallel retry-after-seconds-test
  (testing "the wait a throttle.core exception names, at least 1 s, as it rounds a wait to 0 in its last half second"
    (doseq [[seconds expected] [[15 15] [0 1]]
            :let [message (format "Too many attempts! You must wait %d seconds before trying again." seconds)]]
      (is (= expected (u.throttle/retry-after-seconds (ex-info message {})))))))

(deftest ^:parallel per-key-throttler-test
  (testing "each key has a threshold of its own"
    (let [per-key (u.throttle/make-per-key-throttler :user-id :attempts-threshold 2 :attempt-ttl-ms 60000)]
      (doseq [k [1 2]]
        (dotimes [_ 2]
          (u.throttle/check-per-key per-key k))
        (is (thrown? ExceptionInfo (u.throttle/check-per-key per-key k)))))))

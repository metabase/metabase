(ns metabase.util.throttle-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.throttle :as u.throttle]
   [throttle.core :as throttle]))

(set! *warn-on-reflection* true)

(deftest per-key-throttler-test
  (testing "a check walks only its own key's attempts"
    (let [per-key (u.throttle/make-per-key-throttler :user-id :attempts-threshold 60 :attempt-ttl-ms 60000)
          check   throttle/check
          walked  (atom nil)]
      (doseq [user-id (range 1000)]
        (u.throttle/check-per-key per-key user-id))
      (with-redefs [throttle/check (fn [throttler k]
                                     (reset! walked (count @(:attempts throttler)))
                                     (check throttler k))]
        (u.throttle/check-per-key per-key 1000))
      (is (= 0 @walked)))))

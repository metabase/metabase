(ns mage.dev-instance.ports-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.ports :as ports])
  (:import
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(deftest slot-test
  (testing "the slot is derived from the identity, is the same each time, and is within the range"
    (doseq [identity ["metabase-0a1b2c3d" "metabase-ffffffff" "a-00000000"]]
      (let [slot (ports/slot {:identity identity})]
        (is (<= 0 slot 99))
        (is (= slot (ports/slot {:identity identity}))))))
  (testing "two identities can have different slots"
    (is (< 1 (count (set (map #(ports/slot {:identity (str "metabase-" %)}) (range 20)))))))
  (testing "the --slot option replaces the derived slot"
    (is (= 42 (ports/slot {:identity "metabase-0a1b2c3d" :options {:slot 42}})))
    (is (= 0 (ports/slot {:identity "metabase-0a1b2c3d" :options {:slot 0}})))))

(deftest port-test
  (testing "a port is its base plus the slot"
    (is (= 3042 (ports/port {:options {:slot 42}} :jetty)))
    (is (= 50647 (ports/port {:options {:slot 42}} :nrepl)))
    (is (= 8080 (ports/port {:options {:slot 0}} :frontend-dev))))
  (testing "an unknown kind of port is an error"
    (is (thrown-with-msg? Exception #"Unknown kind of port: :jety" (ports/port {:options {:slot 1}} :jety)))))

(deftest bases-are-a-slot-range-apart-test
  (let [sorted (sort (vals ports/port-bases))]
    (is (every? #(>= % ports/slot-count) (map - (rest sorted) sorted))
        "no two kinds of port can be the same port in different slots")))

(deftest free-test
  (with-open [socket (ServerSocket. 0)]
    (let [taken (.getLocalPort socket)]
      (testing "a port that a program listens on is not free"
        (is (false? (ports/free? taken))))
      (testing "the message names every port in use, and no free one"
        (with-open [second-socket (ServerSocket. 0)]
          (let [also-taken (.getLocalPort second-socket)
                free       (with-open [third (ServerSocket. 0)] (.getLocalPort third))
                message    (ports/clash-message [{:component "backend" :label :jetty :port taken}
                                                 {:component "backend" :label :nrepl :port free}
                                                 {:component "frontend" :label :dev-server :port also-taken}])]
            (is (re-find (re-pattern (str taken " \\(backend jetty\\), " also-taken " \\(frontend dev-server\\)"))
                         message))
            (is (not (re-find (re-pattern (str free)) message)))
            (is (re-find #"--slot" message)))))
      (.close socket)
      (testing "a port that nothing listens on is free, and then there is no message"
        (is (true? (ports/free? taken)))
        (is (nil? (ports/clash-message [{:component "backend" :label :jetty :port taken}])))))))

(ns mage.dev-instance.ports-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.ports :as ports])
  (:import
   (java.net ServerSocket)))

(set! *warn-on-reflection* true)

(defn- open
  [opts]
  (ports/open {} (merge {:component-names ["backend" "frontend" "fixed"]
                         :random-start    (constantly 20000)
                         :free?           (constantly true)}
                        opts)))

(defn- ask
  [settings component-name label]
  (ports/port (ports/asking settings component-name) component-name label))

(deftest port-order-test
  (testing "a pinned port answers before a saved one"
    (let [settings (open {:pins  [["fixed" {"backend" {:jetty 3007}}]]
                          :saved {"backend" {:jetty 15000 :nrepl 15001}}})]
      (is (= 3007 (ask settings "backend" :jetty)))
      (testing "and a saved port before a new one"
        (is (= 15001 (ask settings "backend" :nrepl))))))
  (testing "with neither, the port is the first free one from the random start, and the same when asked again"
    (let [settings (open {})]
      (is (= 20000 (ask settings "backend" :jetty)))
      (is (= 20000 (ask settings "backend" :jetty))))))

(deftest new-port-test
  (testing "a port that something listens on is passed over"
    (is (= 20002 (ask (open {:free? (complement #{20000 20001})}) "backend" :jetty))))
  (testing "a port handed out to the instance is passed over: saved, pinned, or chosen earlier in the run"
    (let [settings (open {:pins  [["fixed" {"frontend" {:dev-server 20001}}]]
                          :saved {"mysql" {:port 20000}}})]
      (is (= 20002 (ask settings "backend" :jetty)))
      (is (= 20003 (ask settings "backend" :nrepl)))))
  (testing "the search wraps from the last port of the range to the first"
    (is (= 10000 (ask (open {:random-start (constantly 32767) :free? (complement #{32767})}) "backend" :jetty))))
  (testing "after a full lap with no free port, the error says so"
    (is (thrown-with-msg? Exception #"No port from 10000 to 32767 is free"
                          (ask (open {:free? (constantly false)}) "backend" :jetty))))
  (testing "without a replacement, the port is in the range and nothing listens on it"
    (let [given (ask (ports/open {} {:component-names ["backend"]}) "backend" :jetty)]
      (is (<= 10000 given 32767))
      (is (true? (ports/free? given))))))

(deftest pin-errors-test
  (testing "a pin that names a component that does not exist"
    (is (thrown-with-msg? Exception #"fixed pins a port of \"backnd\", which is not a component. The components are"
                          (open {:pins [["fixed" {"backnd" {:jetty 3007}}]]}))))
  (testing "one port pinned for two uses"
    (is (thrown-with-msg? Exception #"The port 3007 is pinned for two uses: backend jetty \(by fixed\) and frontend"
                          (open {:pins [["fixed" {"backend" {:jetty 3007}}]
                                        ["other" {"frontend" {:dev-server 3007}}]]}))))
  (testing "one use pinned to two ports"
    (is (thrown-with-msg? Exception #"backend jetty is pinned to two ports: 3007 \(by fixed\) and 3008 \(by other\)"
                          (open {:pins [["fixed" {"backend" {:jetty 3007}}]
                                        ["other" {"backend" {:jetty 3008}}]]}))))
  (testing "a :ports function that returns something else"
    (is (thrown-with-msg? Exception #"The :ports of fixed must return a map of component name to a map of label to port"
                          (open {:pins [["fixed" {"backend" 3007}]]})))))

(deftest close-test
  (testing "the closed settings hold the ports asked for, every port of the instance, and who pinned a port"
    (let [settings (open {:pins  [["fixed" {"backend" {:jetty 3007} "frontend" {:dev-server 3008}}]]
                          :saved {"mysql" {:port 15000}}})]
      (ask settings "backend" :jetty)
      (ask settings "backend" :nrepl)
      (let [closed (ports/close settings ["backend"])]
        (is (= {:ports        {"backend" {:jetty 3007 :nrepl 20000}}
                :saved-ports  {"backend" {:jetty 3007 :nrepl 20000} "mysql" {:port 15000}}
                :pinned-ports {"backend" {:jetty "fixed"}}}
               closed))
        (testing "from which a port is read without asking"
          (is (= 20000 (ports/port closed "backend" :nrepl)))
          (is (= 15000 (ports/port closed "mysql" :port)))
          (is (nil? (ports/port closed "frontend" :dev-server))))
        (testing "and the ports that a component used in the run"
          (is (= {:jetty 3007 :nrepl 20000} (ports/in-use closed "backend")))
          (is (nil? (ports/in-use closed "mysql"))))
        (testing "and where each port came from"
          (is (= [{:component "backend" :label :jetty :port 3007 :source :pinned :pinned-by "fixed"}
                  {:component "backend" :label :nrepl :port 20000 :source :assigned}]
                 (ports/sources closed)))))))
  (testing "a pin whose label its component, which is on, never asks for is an error that lists the labels"
    (let [settings (open {:pins [["fixed" {"backend" {:jety 3007}}]]})]
      (ask settings "backend" :jetty)
      (is (thrown-with-msg? Exception #"fixed pins the port :jety of backend, and .* Its labels are: jetty\."
                            (ports/close settings ["backend"])))
      (testing "and no error when that component is off"
        (is (map? (ports/close settings []))))
      (testing "and no error when that component says that it does not use the port in this run"
        (is (nil? (ports/unused settings "backend" :jety)))
        (is (= {"backend" {:jetty 20000}} (:ports (ports/close settings ["backend"])))))))
  (testing "a component that asks for another's port by a label that the other never asks for is an error"
    (let [settings (open {})]
      (is (= 20000 (ports/port (ports/asking settings "frontend") "backend" :jety)))
      (is (thrown-with-msg? Exception #"frontend asks for the port :jety of backend, and .* backend asks for no port\."
                            (ports/close settings ["backend" "frontend"])))))
  (testing "a component gets the port of another whichever of the two asks first"
    (let [settings (open {})]
      (is (= 20000 (ports/port (ports/asking settings "frontend") "backend" :jetty)))
      (is (= 20000 (ask settings "backend" :jetty)))
      (is (= {:jetty 20000} (ports/in-use settings "backend")))
      (is (nil? (ports/in-use settings "frontend")))
      (is (= {"backend" {:jetty 20000}} (:ports (ports/close settings ["backend" "frontend"]))))))
  (testing "a pin that takes a port that the instance already uses for something else is an error"
    (let [settings (open {:pins  [["fixed" {"backend" {:jetty 15000}}]]
                          :saved {"frontend" {:dev-server 15000}}})]
      (ask settings "backend" :jetty)
      (ask settings "frontend" :dev-server)
      (is (thrown-with-msg? Exception #"backend jetty and frontend dev-server have the same port, 15000"
                            (ports/close settings ["backend" "frontend"]))))))

(deftest shared-port-test
  (testing "a pin that takes the saved port of a component that is off is an error"
    (let [settings (open {:pins  [["fixed" {"backend" {:jetty 15000}}]]
                          :saved {"mysql" {:port 15000}}})]
      (ask settings "backend" :jetty)
      (is (thrown-with-msg? Exception #"backend jetty and mysql port have the same port, 15000"
                            (ports/close settings ["backend"])))))
  (testing "asking for a port of a component that does not exist is an error"
    (is (thrown-with-msg? Exception #"frontend asks for a port of \"backnd\", which is not a component"
                          (ports/port (ports/asking (open {}) "frontend") "backnd" :jetty)))))

(deftest saved-test
  (testing "settings saved before ports were assigned give their :ports"
    (is (= {"backend" {:jetty 3007}} (ports/saved-ports {:ports {"backend" {:jetty 3007}}})))))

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
            (is (not (re-find (re-pattern (str free)) message))))))
      (.close socket)
      (testing "a port that nothing listens on is free, and then there is no message"
        (is (true? (ports/free? taken)))
        (is (nil? (ports/clash-message [{:component "backend" :label :jetty :port taken}])))))))

(ns metabase-enterprise.transforms-python.python-runner-unit-test
  (:require
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-python.python-runner :as python-runner]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:synchronized python-runner-client-timeout-test
  (testing "runner requests are bounded so a slow or unreachable runner cannot pin the calling thread"
    (let [captured (atom nil)
          ok       (fn [opts & _] (reset! captured opts) {:status 200 :body {}})]
      (testing "every request carries a connection and read timeout, and callers can lengthen the read timeout"
        (with-redefs [http/request ok]
          (#'python-runner/python-runner-request "http://runner" :get "/logs" {})
          (is (pos-int? (:connection-timeout @captured)))
          (is (pos-int? (:socket-timeout @captured)))
          (#'python-runner/python-runner-request "http://runner" :post "/execute" {:socket-timeout 1234567})
          (is (= 1234567 (:socket-timeout @captured))
              "a caller-supplied read timeout (as /execute uses) wins over the default")))
      (testing "/execute waits the run timeout plus the margin, and a client timeout reads back as a runner timeout"
        (let [storage {:objects {:output {:url "u"} :output-manifest {:url "u"} :events {:url "u"}}}
              args    {:server-url "http://runner" :code "x" :request-id "r" :run-id 1
                       :source-tables [] :timeout-secs 7 :shared-storage storage}]
          (with-redefs [http/request     ok
                        t2/select-fn->fn (fn [& _] {})]
            (python-runner/execute-python-code-http-call! args)
            (is (= (+ (* 7 1000) @#'python-runner/socket-timeout-ms) (:socket-timeout @captured))))
          (let [cancelled (atom nil)]
            (with-redefs [http/request     (fn [opts & _]
                                             (if (str/ends-with? (:url opts) "/cancel")
                                               (do (reset! cancelled opts) {:status 200 :body {}})
                                               (throw (java.net.SocketTimeoutException. "read timed out"))))
                          t2/select-fn->fn (fn [& _] {})]
              (is (:timeout (:body (python-runner/execute-python-code-http-call! args)))
                  "a hung runner surfaces as a timeout result, not a thrown error")
              (is (= {:request_id "r"} (some-> @cancelled :body json/decode+kw))
                  "and the runner is told to drop the run we stopped waiting for"))))))))

(ns metabase.server.middleware.log-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.server.middleware.log :as mw.log]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest log-info-input-tests
  (testing "log-info handles nil status input"
    (is (true?
         (try
           (#'mw.log/log-info nil)
           true
           (catch Throwable _
             false)))))) ; Make sure it didn't throw NPE

;; just make sure `stats-test` can report application DB information correctly without barfing.
(deftest stats-test
  (testing `log/stats
    (is (re= #"^App DB connections:.*"
             (#'mw.log/stats (fn [] {:info true}))))))

(deftest should-log-request?-test
  (testing "Health check logging can be disabled via env var"
    (mt/with-temp-env-var-value! [mb-health-check-logging-enabled true]
      (is (#'mw.log/should-log-request? {:uri "/api/health"}))
      (is (#'mw.log/should-log-request? {:uri "/livez"}))
      (is (#'mw.log/should-log-request? {:uri "/readyz"})))
    (mt/with-temp-env-var-value! [mb-health-check-logging-enabled false]
      (is (not (#'mw.log/should-log-request? {:uri "/api/health"})))
      (is (not (#'mw.log/should-log-request? {:uri "/livez"})))
      (is (not (#'mw.log/should-log-request? {:uri "/readyz"}))))))

(deftest log-api-call-captures-user-id-from-response-metadata-test
  (testing "log-api-call reads :metabase-user-id from response metadata (#74017)"
    (let [logged-user-id (promise)
          handler        (mw.log/log-api-call
                          (fn [_request respond _raise]
                            (respond (with-meta {:status 200 :body "ok"}
                                                {:metabase-user-id 42}))))]
      (mt/with-dynamic-fn-redefs [mw.log/log-info (fn [info]
                                                    (deliver logged-user-id (get-in info [:log-context :metabase-user-id])))]
        (handler {:request-method :post :uri "/api/session"}
                 identity
                 identity)
        (is (= 42 (deref logged-user-id 1000 :timed-out)))))))

(defn- look-up-a-database-id
  "An app DB lookup in a named function, as the call site the request log should name."
  []
  (t2/select-one-pk :model/Database))

(deftest call-sites-logged-past-threshold-test
  (testing "a request making more app DB statements than the threshold logs where the ones past it came from"
    (let [handler (fn [n]
                    (mw.log/log-api-call
                     (fn [_request respond _raise]
                       (dotimes [_ n] (look-up-a-database-id))
                       (respond {:status 200 :body "ok"}))))
          logged  (fn [n request]
                    (mt/with-log-messages-for-level [messages [metabase.server.middleware.log :info]]
                      ((handler n) (merge {:request-method :get} request) identity identity)
                      (filter #(re-find #"top call sites" %) (map :message (messages)))))]
      (is (=? [#"GET request made 250 app DB statements; top call sites past the first 200: 50 x metabase\.server\.middleware\.log_test\$look_up_a_database_id:\d+.*"]
              (logged 250 {:uri "/api/embed/card/secret-token/query"})))
      (testing "the path, which can hold a token, is never logged"
        (is (not-any? #(str/includes? % "secret-token")
                      (logged 250 {:uri "/api/embed/card/secret-token/query"}))))
      (testing "and a request within the threshold logs nothing extra"
        (is (= [] (logged 50 {:uri "/api/database/1"})))))))

(deftest ^:parallel parse-call-site-threshold-test
  (testing "A value that is not a whole number falls back to the default rather than stopping startup"
    (is (= 200 (#'mw.log/parse-call-site-threshold nil 200)))
    (is (= 200 (#'mw.log/parse-call-site-threshold "" 200)))
    (is (= 50 (#'mw.log/parse-call-site-threshold " 50 " 200)))
    (is (= 200 (#'mw.log/parse-call-site-threshold "fifty" 200)))))

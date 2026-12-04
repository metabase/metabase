(ns metabase.warehouses.util-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.warehouses.util :as warehouses.util]))

(deftest test-database-connection-exception-test
  (let [cause (java.net.UnknownHostException. "warehouse.example.invalid")]
    (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details?
                                (fn [& _]
                                  (throw (ex-info "The connection attempt failed."
                                                  {:message "The connection attempt failed."}
                                                  cause)))]
      (testing "the failure map that the API sends to the client has no exception"
        (is (= {:message "The connection attempt failed."}
               (warehouses.util/test-database-connection :h2 {:db "mem:x"} :log-exception false))))
      (testing "with `:exception? true`, it has the exception, with its causes"
        (let [{:keys [message exception]} (warehouses.util/test-database-connection :h2 {:db "mem:x"}
                                                                                    :log-exception false
                                                                                    :exception?    true)]
          (is (= "The connection attempt failed." message))
          (is (identical? cause (ex-cause exception))))))))

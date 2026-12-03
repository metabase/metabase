(ns metabase.query-processor.writeback-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.query-processor.writeback :as qp.writeback]
   [metabase.test :as mt]))

(driver/register! ::mbql-5-native-query-driver, :parent :h2)

;; return the query the driver is asked to execute, instead of executing it
(defmethod driver/execute-write-query! ::mbql-5-native-query-driver
  [_driver query]
  query)

(driver/register! ::legacy-native-query-driver, :parent ::mbql-5-native-query-driver)

(defmethod driver/database-supports? [::legacy-native-query-driver :mbql-5-native-query-execution]
  [_driver _feature _database]
  false)

(defn- write-query-handed-to-driver! [driver]
  ;; build the query before binding the driver: the test data is H2's
  (let [query (-> (lib/native-query (mt/metadata-provider) "UPDATE VENUES SET PRICE = ? WHERE ID = ?")
                  (lib/update-query-stage 0 assoc :params [2 1]))]
    (mt/with-test-user :crowberto
      (driver/with-driver driver
        (qp.writeback/execute-write-query! query)))))

(deftest execute-write-query-mbql-5-native-query-test
  (testing "A driver that supports :mbql-5-native-query-execution is handed a native-only MBQL 5 write query"
    (is (=? {:lib/type :mbql/query
             :database (mt/id)
             :stages   [{:lib/type :mbql.stage/native
                         :native   "UPDATE VENUES SET PRICE = ? WHERE ID = ?"
                         :params   [2 1]}]}
            (write-query-handed-to-driver! ::mbql-5-native-query-driver)))))

(deftest execute-write-query-legacy-native-query-test
  (testing "A driver that does not support :mbql-5-native-query-execution is handed the write query in the legacy shape"
    (is (=? {:database (mt/id)
             :type     :native
             :native   {:query  "UPDATE VENUES SET PRICE = ? WHERE ID = ?"
                        :params [2 1]}
             :lib/type (symbol "nil #_\"key is not present.\"")
             :stages   (symbol "nil #_\"key is not present.\"")}
            (write-query-handed-to-driver! ::legacy-native-query-driver)))))

(ns metabase.query-processor.execute-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.execute-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]))

(deftest ^:parallel native-form-test
  (testing "Native form should have inlined parameters."
    (is (=? {:status :completed
             :data   {:native_form {:query "SELECT \"PUBLIC\".\"CATEGORIES\".\"ID\" AS \"ID\" FROM \"PUBLIC\".\"CATEGORIES\" WHERE \"PUBLIC\".\"CATEGORIES\".\"NAME\" = 'BBQ' LIMIT 1"}}}
            (qp/process-query (mt/mbql-query categories {:fields [$id]
                                                         :filter [:= $name "BBQ"]
                                                         :limit  1}))))))

(driver/register! ::legacy-native-query-driver, :parent :h2)

(defmethod driver/database-supports? [::legacy-native-query-driver :mbql-5-native-query-execution]
  [_driver _feature _database]
  false)

(defn- query-handed-to-driver
  "Run `query` with `driver`, and return the query the QP hands to the driver to execute."
  [driver query]
  (let [handed-to-driver (atom nil)]
    (driver/with-driver driver
      (binding [qp.pipeline/*execute* (fn [_driver executed-query respond]
                                        (reset! handed-to-driver executed-query)
                                        (respond {:cols []} []))]
        (qp/process-query query)))
    @handed-to-driver))

(defn- native-venues-query []
  (-> (lib/native-query (mt/metadata-provider) "SELECT ID FROM VENUES WHERE PRICE = ?")
      (lib/update-query-stage 0 assoc :params [2])))

(defn- mbql-venues-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))])
        (lib/limit 3))))

(def ^:private compiled-mbql-venues-query
  "SELECT \"PUBLIC\".\"VENUES\".\"ID\" AS \"ID\" FROM \"PUBLIC\".\"VENUES\" LIMIT 3")

(deftest ^:parallel execute-mbql-5-native-query-test
  (testing "A driver that supports :mbql-5-native-query-execution is handed a native-only MBQL 5 query"
    (testing "for a native query"
      (is (=? {:lib/type           :mbql/query
               :database           (mt/id)
               :stages             [{:lib/type :mbql.stage/native
                                     :native   "SELECT ID FROM VENUES WHERE PRICE = ?"
                                     :params   [2]}]
               :qp/original-stages (symbol "nil #_\"key is not present.\"")}
              (query-handed-to-driver :h2 (native-venues-query)))))
    (testing "for a query compiled from MBQL, with the MBQL stages in :qp/original-stages"
      (is (=? {:lib/type           :mbql/query
               :database           (mt/id)
               :stages             [{:lib/type :mbql.stage/native
                                     :native   compiled-mbql-venues-query}]
               :qp/original-stages [{:lib/type     :mbql.stage/mbql
                                     :source-table (mt/id :venues)
                                     :limit        3}]}
              (query-handed-to-driver :h2 (mbql-venues-query)))))))

(deftest ^:parallel execute-legacy-native-query-test
  (testing "A driver that does not support :mbql-5-native-query-execution is handed the same query in the legacy shape"
    (testing "for a native query"
      (is (=? {:database           (mt/id)
               :type               :native
               :native             {:query  "SELECT ID FROM VENUES WHERE PRICE = ?"
                                    :params [2]}
               :lib/type           (symbol "nil #_\"key is not present.\"")
               :stages             (symbol "nil #_\"key is not present.\"")
               :qp/original-stages (symbol "nil #_\"key is not present.\"")}
              (query-handed-to-driver ::legacy-native-query-driver (native-venues-query)))))
    (testing "for a query compiled from MBQL: the MBQL stages stay MBQL 5, and there is no legacy MBQL :query"
      (is (=? {:database           (mt/id)
               :type               :native
               :native             {:query compiled-mbql-venues-query}
               :qp/original-stages [{:lib/type     :mbql.stage/mbql
                                     :source-table (mt/id :venues)
                                     :limit        3}]
               :query              (symbol "nil #_\"key is not present.\"")
               :lib/type           (symbol "nil #_\"key is not present.\"")
               :stages             (symbol "nil #_\"key is not present.\"")}
              (query-handed-to-driver ::legacy-native-query-driver (mbql-venues-query)))))))

(deftest ^:parallel stub-database-query-test
  (testing "A query on a stub database is refused before the driver is asked to run it"
    (let [mp        (lib.tu/merged-mock-metadata-provider meta/metadata-provider {:database {:is-stub true}})
          executed? (atom false)]
      (binding [qp.pipeline/*execute* (fn [_driver _query respond]
                                        (reset! executed? true)
                                        (respond {:cols []} []))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"placeholder with no connection details"
                              (qp/process-query (lib/native-query mp "SELECT 1")))))
      (is (false? @executed?)))))

(ns metabase-enterprise.sandbox.required-filter-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.required-filter-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.test :as met]
   [metabase.test :as mt]))

(deftest sandboxed-user-required-filter-test
  (testing "a user in a sandbox on orders whose question leaves created_at out"
    (met/with-gtaps! {:gtaps {:orders {:query (mt/mbql-query orders {:fields [$id $user_id $product_id $total]})}}}
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders :created_at)
                                                             :required_filter_set_at   (t/offset-date-time)}
        (testing "gets the 400 for a new query on orders with no filter on created_at"
          (is (=? {:status "failed"
                   :error  "Queries on Orders need a filter on Created At."}
                  (mt/user-http-request :rasta :post 400 "dataset" (mt/mbql-query orders {:limit 1})))))
        (testing "can still run a saved question on orders"
          (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query orders {:limit 1})}]
            (is (=? {:status    "completed"
                     :row_count 1}
                    (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))))))))))

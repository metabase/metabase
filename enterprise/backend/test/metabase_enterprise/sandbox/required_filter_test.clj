(ns metabase-enterprise.sandbox.required-filter-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.required-filter-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.test :as met]
   [metabase.explorations.query-plan.context :as qp.context]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private masked-message "Queries on Orders need a filter on a column you cannot access.")

(defn- card-body [query]
  {:name                   (mt/random-name)
   :type                   "question"
   :display                "table"
   :visualization_settings {}
   :dataset_query          query})

(deftest ^:synchronized sandboxed-user-required-filter-test
  (testing "a user in a sandbox on orders whose question leaves created_at out"
    (met/with-gtaps! {:gtaps {:orders {:query (mt/mbql-query orders {:fields [$id $user_id $product_id $total]})}}}
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders :created_at)
                                                             :required_filter_default  {:type     "filter"
                                                                                        :operator "time-interval"
                                                                                        :args     [-30 "day"]}
                                                             :required_filter_set_at   (t/offset-date-time)}
        (testing "reads no required filter in the query metadata of orders"
          (is (=? {:required_filter_field_id nil
                   :required_filter_default  nil}
                  (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :orders))))))
        (testing "gets a 400 that does not name created_at for a new query on orders with no filter on it"
          (is (=? {:status "failed"
                   :error  masked-message}
                  (mt/user-http-request :rasta :post 400 "dataset" (mt/mbql-query orders {:limit 1})))))
        (testing "gets the same message when saving a new question on orders with no filter on created_at"
          (mt/with-model-cleanup [:model/Card]
            (is (= masked-message
                   (mt/user-http-request :rasta :post 400 "card" (card-body (mt/mbql-query orders)))))))
        (testing "can still run a saved question on orders"
          (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query orders {:limit 1})}]
            (is (=? {:status    "completed"
                     :row_count 1}
                    (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))))))
        (let [default {:type "filter" :operator "time-interval" :args [-30 "day"]}]
          (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_default default}
            (testing (str "with the default " (pr-str default) " gets the same message from the table data and from "
                          "an x-ray of orders")
              (is (= masked-message
                     (mt/user-http-request :rasta :get 400 (format "table/%d/data" (mt/id :orders)))))
              (is (= masked-message
                     (mt/user-http-request :rasta :get 400
                                           (format "automagic-dashboards/table/%d" (mt/id :orders)))))))))
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders :total)
                                                             :required_filter_set_at   (t/offset-date-time)}
        (testing "reads a required field that the sandbox keeps in the query metadata of orders"
          (is (=? {:required_filter_field_id (mt/id :orders :total)}
                  (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :orders))))))
        (testing "gets the 400 that names a required field that the sandbox keeps"
          (is (=? {:status "failed"
                   :error  "Queries on Orders need a filter on Total."}
                  (mt/user-http-request :rasta :post 400 "dataset" (mt/mbql-query orders {:limit 1})))))))))

(defn- orders-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :orders)))))

(deftest ^:synchronized exploration-query-hidden-required-field-test
  (testing "an exploration of a metric with no filter does not name or add a required field the creator cannot see"
    (met/with-gtaps! {:gtaps {:orders {:query (let [query (orders-query)]
                                                (lib/with-fields query
                                                  (for [column [:id :user_id :product_id :total]]
                                                    (lib.metadata/field query
                                                                        (mt/id :orders column)))))}}}
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                               {:required_filter_field_id (mt/id :orders :created_at)
                                :required_filter_default  {:type "filter", :operator "time-interval", :args [-30 "day"]}
                                :required_filter_set_at   (t/offset-date-time)}
        (mt/with-temp [:model/Card              {card-id :id}        {:type          :metric
                                                                      :dataset_query (lib/aggregate (orders-query)
                                                                                                    (lib/count))}
                       :model/Exploration       {exploration-id :id} {:name "x"}
                       :model/ExplorationThread {thread-id :id}      {:exploration_id exploration-id}
                       :model/ExplorationBlock  {block-id :id}       {:exploration_thread_id thread-id
                                                                      :metrics               [{:card_id card-id}]
                                                                      :dimensions            [{:dimension-id "d1"}]}
                       :model/ExplorationPage   {page-id :id}        {:exploration_block_id block-id
                                                                      :card_id              card-id
                                                                      :dimension_id         "d1"
                                                                      :query_type           "default"}]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               (re-pattern masked-message)
               (qp.context/build-row-context {:card_id card-id, :dimension_id "d1", :page_id page-id}))))))))

(deftest ^:synchronized query-metadata-statement-count-does-not-grow-with-sandboxed-rules-test
  (testing "the query metadata's app DB statement count does not depend on how many sandboxed Tables have a rule"
    (met/with-gtaps! {:gtaps {:orders   {:query (mt/mbql-query orders)}
                              :products {:query (mt/mbql-query products)}
                              :people   {:query (mt/mbql-query people)}}}
      (let [rule      (fn [table]
                        {:required_filter_field_id (mt/id table :created_at)
                         :required_filter_default  {:type "filter" :operator "time-interval" :args [-30 "day"]}
                         :required_filter_set_at   (t/offset-date-time)})
            count-for (fn [people-rule]
                        (mt/with-temp-vals-in-db :model/Table (mt/id :orders) (rule :orders)
                          (mt/with-temp-vals-in-db :model/Table (mt/id :products) (rule :products)
                            (mt/with-temp-vals-in-db :model/Table (mt/id :people) people-rule
                              (t2/with-call-count [call-count]
                                (mt/user-http-request :rasta :post 200 "dataset/query_metadata"
                                                      (mt/mbql-query orders {:limit 1}))
                                (call-count))))))]
        (count-for {:required_filter_field_id nil})
        (is (= (count-for {:required_filter_field_id nil})
               (count-for (rule :people))))))))

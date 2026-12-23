(ns metabase-enterprise.sandbox.required-filter-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.required-filter-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.test :as met]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(def ^:private masked-message "Queries on Orders need a filter.")

(defn- orders-over
  "A query on `orders` with a filter that keeps the rows whose `total` is over `total`."
  [total]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :total)) total)))))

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
                                                             :required_filter_default  {:type  "relative-date"
                                                                                        :value -30
                                                                                        :unit  "day"}
                                                             :required_filter_set_at   (t/offset-date-time)}
        (testing "reads no required filter in the query metadata of orders"
          (is (=? {:required_filter_field_id nil
                   :required_filter_default  nil}
                  (mt/user-http-request :rasta :get 200 (format "table/%d/query_metadata" (mt/id :orders))))))
        (testing "gets a 400 that does not name created_at for a new query on orders with no filter"
          (let [response (mt/user-http-request :rasta :post 400 "dataset" (mt/mbql-query orders {:limit 1}))]
            (is (=? {:status "failed"
                     :error  masked-message}
                    response))
            (is (not (re-find #"(?i)created.?at" (json/encode response))))))
        (testing "can run a new query on orders with a filter on a column the sandbox keeps"
          (is (=? {:status    "completed"
                   :row_count 1}
                  (mt/user-http-request :rasta :post 202 "dataset"
                                        (dissoc (lib/limit (orders-over 0) 1) :lib/metadata)))))
        (testing "gets the same message when saving a new question on orders with no filter"
          (mt/with-model-cleanup [:model/Card]
            (is (= masked-message
                   (mt/user-http-request :rasta :post 400 "card" (card-body (mt/mbql-query orders)))))))
        (testing "can still run a saved question on orders"
          (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query orders {:limit 1})}]
            (is (=? {:status    "completed"
                     :row_count 1}
                    (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id card)))))))
        (let [default {:type "relative-date" :value -30 :unit "day"}]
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
        (testing "gets the same 400 with a required field that the sandbox keeps"
          (is (=? {:status "failed"
                   :error  masked-message}
                  (mt/user-http-request :rasta :post 400 "dataset" (mt/mbql-query orders {:limit 1})))))))))

(defn- orders-without-created-at
  "A sandbox query on `orders` that leaves out `created_at`."
  []
  (let [mp    (lib-be/application-database-metadata-provider (mt/id))
        query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
    (lib/with-fields query (mapv #(lib.metadata/field mp (mt/id :orders %)) [:id :user_id :product_id :total]))))

(deftest ^:synchronized sandboxed-user-default-segment-test
  (testing "a user in a sandbox that hides the required field of orders, which has a default segment"
    (met/with-gtaps! {:gtaps {:orders {:query (orders-without-created-at)}}}
      (mt/with-temp [:model/Segment {segment-id :id} {:name       "Over 100"
                                                      :table_id   (mt/id :orders)
                                                      :definition (orders-over 100)}]
        (mt/user-http-request :crowberto :put 200 (str "table/" (mt/id :orders))
                              {:required_filter_field_id (mt/id :orders :created_at)
                               :required_filter_default  {:type "relative-date" :value -30 :unit "day"}
                               :default_segment_id       segment-id})
        (testing "gets the rows of the segment as the table data"
          (let [{{:keys [cols rows]} :data} (mt/user-http-request :rasta :get 202
                                                                  (format "table/%d/data" (mt/id :orders)))
                total                       (u/index-of #(= "TOTAL" (:name %)) cols)]
            (is (seq rows))
            (is (every? #(> (nth % total) 100) rows))))
        (testing "gets an x-ray of orders, whose card with no filter of its own has the segment and no default filter"
          (let [filters (for [{{query :dataset_query} :card} (:dashcards (mt/user-http-request
                                                                          :rasta :get 200
                                                                          (format "automagic-dashboards/table/%d"
                                                                                  (mt/id :orders))))
                              :when query]
                          (map first (:filters (first (:stages query)))))]
            (is (some #{["segment"]} filters))
            (is (every? #(some #{"segment"} %) filters))))
        (testing "gets the 400 for an x-ray of a question on orders with no filter, which gets no default segment"
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/aggregate (orders-without-created-at)
                                                                                  (lib/count))}]
            (is (= masked-message
                   (mt/user-http-request :rasta :get 400
                                         (format "automagic-dashboards/question/%d" card-id))))))))))

(deftest ^:synchronized query-metadata-statement-count-does-not-grow-with-sandboxed-rules-test
  (testing "the query metadata's app DB statement count does not depend on how many sandboxed Tables have a rule"
    (met/with-gtaps! {:gtaps {:orders   {:query (mt/mbql-query orders)}
                              :products {:query (mt/mbql-query products)}
                              :people   {:query (mt/mbql-query people)}}}
      (let [rule      (fn [table]
                        {:required_filter_field_id (mt/id table :created_at)
                         :required_filter_default  {:type "relative-date" :value -30 :unit "day"}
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

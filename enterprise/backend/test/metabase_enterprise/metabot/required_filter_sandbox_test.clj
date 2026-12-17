(ns metabase-enterprise.metabot.required-filter-sandbox-test
  "The rule for new queries in the Table details that agents read, for a user whose column sandbox hides or keeps the
  required field."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.browse :as tools.browse]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- orders-without-created-at
  "A sandbox query on `orders` that leaves out `created_at`."
  []
  {:database (mt/id)
   :type     :query
   :query    {:source-table (mt/id :orders)
              :fields       [[:field (mt/id :orders :id) nil]
                             [:field (mt/id :orders :user_id) nil]
                             [:field (mt/id :orders :total) nil]]}})

(defn- set-orders-rule! [rule]
  (mt/user-http-request :crowberto :put 200 (str "table/" (mt/id :orders)) rule))

(defn- get-fields-rule []
  (-> (tools.browse/browse-data {:action "get_fields" :table_ids [(mt/id :orders)]} {})
      :content first :text v2.tu/strip-data-boundary str/split-lines first json/decode+kw
      :tables first :new_query_rule))

(deftest ^:synchronized sandboxed-required-field-is-masked-test
  (met/with-gtaps! {:gtaps {:orders {:query (orders-without-created-at)}}}
    (let [mp       (lib-be/application-database-metadata-provider (mt/id))
          orders   (lib.metadata/table mp (mt/id :orders))
          quantity (lib.metadata/field mp (mt/id :orders :quantity))]
      (mt/with-temp [:model/Segment {segment-id :id} {:name       "Big orders"
                                                      :table_id   (mt/id :orders)
                                                      :definition (-> (lib/query mp orders)
                                                                      (lib/filter (lib/> quantity 4)))}]
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                           :required_filter_default  {:type "relative-date" :value -30 :unit "day"}
                           :default_segment_id       segment-id})
        (let [rule {:note            (str "New queries on this table need a filter on a column the user cannot "
                                          "access, so the user cannot start a new query from this table and should "
                                          "use saved questions or queries built on them. New queries on this table "
                                          "start with the segment \"Big orders\" (id " segment-id "): add it, and "
                                          "leave it out only when the user asks for all rows.")
                    :default_segment {:id segment-id :name "Big orders"}}]
          (testing "Metabot Table details name no part of the required filter, and keep the segment"
            (is (= rule (-> (entity-details/get-table-details {:entity-type :table :entity-id (mt/id :orders)})
                            :structured-output :new_query_rule))))
          (testing "MCP get_fields name no part of the required filter, and keep the segment"
            (is (= rule (get-fields-rule)))))
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :total)
                           :required_filter_default  nil
                           :default_segment_id       nil})
        (let [rule {:required_filter {:field_id (mt/id :orders :total)}}]
          (testing "Metabot Table details name a required field that the sandbox keeps"
            (is (=? rule (-> (entity-details/get-table-details {:entity-type :table :entity-id (mt/id :orders)})
                             :structured-output :new_query_rule))))
          (testing "MCP get_fields name a required field that the sandbox keeps"
            (is (=? rule (get-fields-rule)))))))))

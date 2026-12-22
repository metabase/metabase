(ns metabase-enterprise.metabot.required-filter-sandbox-test
  "The rule for new queries in the Table details that agents read, and the queries that agents build, for a user whose
  column sandbox hides or keeps the required field."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.browse :as tools.browse]
   ;; Register the MCP tools these tests call.
   [metabase.mcp.v2.tools.query]
   [metabase.mcp.v2.tools.visualize]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment metabase.mcp.v2.tools.query/keep-me metabase.mcp.v2.tools.visualize/keep-me)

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
      (mt/with-temp [:model/Segment
                     {segment-id :id, entity-id :entity_id}
                     {:name       "Big orders"
                      :table_id   (mt/id :orders)
                      :definition (-> (lib/query mp orders)
                                      (lib/filter (lib/> quantity 4)))}]
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                           :required_filter_default  {:type "filter" :operator "time-interval" :args [-30 "day"]}
                           :default_segment_id       segment-id})
        (let [rule (fn [segment-ref]
                     {:note            (str "New queries on this table need a filter on a column the user cannot "
                                            "access, so the user cannot start a new query from this table and should "
                                            "use saved questions or queries built on them. New queries on this table "
                                            "start with the segment \"Big orders\" (" segment-ref "): add it, and "
                                            "leave it out only when the user asks for all rows.")
                      :default_segment {:id segment-id :name "Big orders"}})]
          (testing "Metabot Table details name no part of the required filter, and keep the segment"
            (is (= (rule (str "portable_entity_id " entity-id))
                   (-> (entity-details/get-table-details {:entity-type :table :entity-id (mt/id :orders)})
                       :structured-output :new_query_rule))))
          (testing "MCP get_fields name no part of the required filter, and keep the segment"
            (is (= (rule (str "id " segment-id)) (get-fields-rule)))))
        (set-orders-rule! {:default_segment_id nil})
        (testing "MCP get_fields tell of a required field that the sandbox hides on a Table with no default segment"
          (is (= {:note (str "New queries on this table need a filter on a column the user cannot access, so the "
                             "user cannot start a new query from this table and should use saved questions or "
                             "queries built on them.")}
                 (get-fields-rule))))
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :total)
                           :required_filter_default  nil
                           :default_segment_id       nil})
        (let [rule {:required_filter {:field_id (mt/id :orders :total)}}]
          (testing "Metabot Table details name a required field that the sandbox keeps"
            (is (=? rule (-> (entity-details/get-table-details {:entity-type :table :entity-id (mt/id :orders)})
                             :structured-output :new_query_rule))))
          (testing "MCP get_fields name a required field that the sandbox keeps"
            (is (=? rule (get-fields-rule)))))))))

(defn- agent-orders-query
  "A query on `orders` with no filter, as an agent writes it, in the Database named `db-name`."
  [db-name]
  {:lib/type "mbql/query"
   :stages   [{:lib/type     "mbql.stage/mbql"
               :source-table [db-name "PUBLIC" "ORDERS"]
               :limit        5}]})

(def ^:private hidden-violation-message
  "Queries on Orders need a filter on a column you cannot access.")

(def ^:private hidden-recovery-hint
  (str "The user cannot start a new query from this table because they cannot access "
       "the required filter column. Use saved questions or models built on this table instead."))

(deftest ^:synchronized sandboxed-required-field-gets-no-default-filter-test
  (met/with-gtaps! {:gtaps {:orders {:query (orders-without-created-at)}}}
    (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                       :required_filter_default  {:type "filter" :operator "time-interval" :args [-30 "day"]}})
    ;; the sandbox runs on a copy of the Database, which has the name of the original
    (t2/update! :model/Database :id (mt/id) {:name "Sandboxed copy"})
    (testing "construct_notebook_query rejects without naming created_at"
      (let [failure (mt/with-current-user (mt/user->id :rasta)
                      (metabot.tu/tool-failure construct/construct-notebook-query-tool
                                               {:query (agent-orders-query "Sandboxed copy")}))]
        (is (= {:class :recoverable
                :code  :metabase.metabot.tools.recoverable.pipeline/missing-required-filter
                :text  (str hidden-violation-message "\n" hidden-recovery-hint)}
               failure))))
    (testing "visualize_query rejects without minting a handle or naming created_at"
      (let [outcome (mt/with-current-user (mt/user->id :rasta)
                      (registry/call-tool v2.tu/all-scopes (str (random-uuid)) "visualize_query"
                                          {:query (agent-orders-query "Sandboxed copy")}
                                          {:supports-mcp-ui? true}))
            text    (-> outcome :result :content first :text)]
        (is (true? (-> outcome :result :isError)))
        (is (nil? (-> outcome :result :structuredContent :query_handle)))
        (is (str/includes? text hidden-violation-message))
        (is (str/includes? text hidden-recovery-hint))
        (is (not (re-find #"(?i)created" text)))))
    (testing "execute_query(validate_only=true) rejects without minting a handle or naming created_at"
      (let [outcome (mt/with-current-user (mt/user->id :rasta)
                      (registry/call-tool v2.tu/all-scopes (str (random-uuid)) "execute_query"
                                          {:query         (agent-orders-query "Sandboxed copy")
                                           :validate_only true}))
            text    (-> outcome :result :content first :text)]
        (is (true? (-> outcome :result :isError)))
        (is (str/includes? text hidden-violation-message))
        (is (str/includes? text hidden-recovery-hint))
        (is (not (re-find #"(?i)created" text)))))))

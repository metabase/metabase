(ns metabase.metabot.required-filter-test
  "Agents and a Table's required filter: the queries that Metabot, the MCP tools and the agent API build, and the Table
  details they read. The shared setup is `orders` with a required filter on `created_at` and a default segment, set
  through the Table API."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.api-scope.core :as api-scope]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.queries :as v2.queries]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.browse :as tools.browse]
   ;; Register the MCP tools these tests call.
   [metabase.mcp.v2.tools.query]
   [metabase.mcp.v2.tools.visualize]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.metabot.tools :as tools]
   [metabase.metabot.tools.construct :as construct]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment metabase.mcp.v2.tools.query/keep-me metabase.mcp.v2.tools.visualize/keep-me)

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(def ^:private past-30-days {:type "relative-date" :value -30 :unit "day"})

(def ^:private violation-message "Queries on Orders need a filter on Created At.")

(defn- set-orders-rule! [rule]
  (mt/user-http-request :crowberto :put 200 (str "table/" (mt/id :orders)) rule))

(defn- do-with-orders-rule!
  "Run `thunk` with the id of the default segment of `orders` while `orders` has a required filter on `created_at` with
  the default value `default`."
  [default thunk]
  (let [mp       (lib-be/application-database-metadata-provider (mt/id))
        orders   (lib.metadata/table mp (mt/id :orders))
        quantity (lib.metadata/field mp (mt/id :orders :quantity))]
    (mt/with-temp [:model/Segment {segment-id :id} {:name       "Big orders"
                                                    :table_id   (mt/id :orders)
                                                    :definition (lib/filter (lib/query mp orders) (lib/> quantity 4))}]
      (try
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                           :required_filter_default  default
                           :default_segment_id       segment-id})
        (thunk segment-id)
        (finally
          (set-orders-rule! {:required_filter_field_id nil
                             :required_filter_default  nil
                             :default_segment_id       nil}))))))

(defn- orders-ref [& more]
  (into [(:name (mt/db)) "PUBLIC" "ORDERS"] more))

(defn- orders-query
  "A query on `orders` as an agent writes it, with `filters` in its first stage."
  [& filters]
  {:lib/type "mbql/query"
   :stages   [(cond-> {:lib/type     "mbql.stage/mbql"
                       :source-table (orders-ref)
                       :limit        5}
                (seq filters) (assoc :filters (vec filters)))]})

(defn- created-at-filter []
  [">" {} ["field" {} (orders-ref "CREATED_AT")] "2018-01-01"])

(defn- default-filters
  "The first-stage filters of a query that got the default of the required filter and nothing else."
  []
  [[:time-interval {} [:field {} (mt/id :orders :created_at)]
    (:value past-30-days) (keyword (:unit past-30-days))]])

;;; ------------------------------------------------------ Metabot -----------------------------------------------------

(defn- construct!
  "Call `construct_notebook_query` as rasta and return its structured output."
  [query]
  (mt/with-current-user (mt/user->id :rasta)
    (:structured-output (metabot.tu/call-tool construct/construct-notebook-query-tool {:query query}))))

(defn- run-query!
  "Call `run_query` as rasta on `query`, as the agent loop does after `construct_notebook_query`. Returns the output the
  model reads."
  [query]
  (mt/with-temp [:model/MetabotConversation {conversation-id :id} {:user_id (mt/user->id :rasta)}]
    (mt/with-temporary-setting-values [metabot-query-execution-enabled? true]
      (mt/with-current-user (mt/user->id :rasta)
        (let [entries (binding [scope/*current-user-scope* api-scope/unrestricted]
                        (tools/->entries [#'tools/run-query-tool]
                                         (atom {:conversation-id conversation-id
                                                :state           {:queries {"q1" query}}})
                                         nil
                                         :internal))]
          (:output ((:fn (get entries "run_query")) {:query_id "q1"})))))))

(defn- ran? [output] (str/includes? output "<query_results"))

(deftest ^:synchronized metabot-default-filter-test
  (do-with-orders-rule!
   past-30-days
   (fn [_segment-id]
     (testing "construct_notebook_query adds the default of the required filter and no segment"
       (let [{:keys [query query-json]} (construct! (orders-query))]
         (is (=? (default-filters) (lib/filters query)))
         (testing "the query the model reads back has it too"
           (is (= 1 (count (get-in query-json ["stages" 0 "filters"])))))
         (is (ran? (run-query! query))))))))

(deftest ^:synchronized metabot-no-default-value-test
  (do-with-orders-rule!
   nil
   (fn [_segment-id]
     (testing "with no default value nothing is added, and run_query reports what is missing"
       (let [{:keys [query]} (construct! (orders-query))]
         (is (empty? (lib/filters query)))
         (is (str/includes? (run-query! query) violation-message))))
     (testing "a query with a filter on created_at runs"
       (is (ran? (run-query! (:query (construct! (orders-query (created-at-filter)))))))))))

(deftest metabot-no-rule-test
  (testing "a Table with no rule gets no filter"
    (is (empty? (lib/filters (:query (construct! (orders-query))))))))

;;; ---------------------------------------------------- MCP tools -----------------------------------------------------

(defn- call-mcp! [tool-name args]
  (mt/with-current-user (mt/user->id :rasta)
    (registry/call-tool v2.tu/all-scopes (str (random-uuid)) tool-name args)))

(defn- mcp-text [outcome] (-> outcome :result :content first :text))

(defn- mcp-error? [outcome] (boolean (or (:error outcome) (-> outcome :result :isError))))

(defn- execute-query! [session-id query]
  (mt/with-current-user (mt/user->id :rasta)
    (registry/call-tool v2.tu/all-scopes session-id "execute_query" {:query query})))

(deftest ^:synchronized mcp-default-filter-test
  (do-with-orders-rule!
   past-30-days
   (fn [_segment-id]
     (testing "execute_query adds the default of the required filter and no segment, and runs"
       (let [session-id (str (random-uuid))
             outcome    (execute-query! session-id (orders-query))
             handle     (-> outcome mcp-text v2.tu/strip-data-boundary str/split-lines first json/decode+kw
                            :query_handle)
             stored     (mt/with-current-user (mt/user->id :rasta)
                          (:query (v2.queries/resolve-query-handle! session-id (mt/user->id :rasta) handle)))]
         (is (not (mcp-error? outcome)))
         (is (=? (default-filters)
                 (lib/filters (lib/query (lib-be/application-database-metadata-provider (mt/id)) stored)))))))))

(deftest ^:synchronized mcp-visualize-default-filter-test
  (do-with-orders-rule!
   past-30-days
   (fn [_segment-id]
     (testing "visualize_query adds the default of the required filter and no segment to the query it stores"
       (let [session-id (str (random-uuid))
             outcome    (mt/with-current-user (mt/user->id :rasta)
                          (registry/call-tool v2.tu/all-scopes session-id "visualize_query" {:query (orders-query)}
                                              {:supports-mcp-ui? true}))
             stored     (mt/with-current-user (mt/user->id :rasta)
                          (:query (v2.queries/resolve-query-handle! session-id (mt/user->id :rasta)
                                                                    (-> outcome :result :structuredContent
                                                                        :query_handle))))]
         (is (not (mcp-error? outcome)))
         (is (=? (default-filters)
                 (lib/filters (lib/query (lib-be/application-database-metadata-provider (mt/id)) stored)))))))))

(deftest ^:synchronized mcp-no-default-value-test
  (do-with-orders-rule!
   nil
   (fn [_segment-id]
     (testing "with no default value execute_query returns what is missing"
       (let [outcome (execute-query! (str (random-uuid)) (orders-query))]
         (is (mcp-error? outcome))
         (is (str/includes? (mcp-text outcome) violation-message))))
     (testing "a query with a filter on created_at runs"
       (is (not (mcp-error? (execute-query! (str (random-uuid)) (orders-query (created-at-filter))))))))))

(deftest ^:synchronized mcp-pre-existing-question-test
  (testing "a question saved before the rule runs as stored, and a query built on it runs"
    (let [mp (lib-be/application-database-metadata-provider (mt/id))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                :created_at    (t/minus (t/offset-date-time) (t/days 1))}]
        (do-with-orders-rule!
         nil
         (fn [_segment-id]
           (is (not (mcp-error? (call-mcp! "run_saved_question" {:id card-id :row_limit 5}))))
           (is (not (mcp-error? (execute-query! (str (random-uuid))
                                                {:lib/type "mbql/query"
                                                 :stages   [{:lib/type    "mbql.stage/mbql"
                                                             :source-card card-id
                                                             :limit       5}]}))))))))))

(defn- get-fields! [table-id]
  (-> (call-mcp! "browse_data" {:action "get_fields" :table_ids [table-id]})
      mcp-text v2.tu/strip-data-boundary str/split-lines first json/decode+kw :tables first))

(deftest ^:synchronized mcp-get-fields-test
  (do-with-orders-rule!
   past-30-days
   (fn [segment-id]
     (testing "get_fields shows the rule"
       (is (=? {:note            #(str/includes? % (str "Its default filter is \"Created At is in the previous 30 "
                                                        "days\". The query-building tools add it when a new query "
                                                        "has no filter on the field, but the query of a saved "
                                                        "question must contain it."))
                :required_filter {:field_id       (mt/id :orders :created_at)
                                  :field_name     "CREATED_AT"
                                  :default_filter "Created At is in the previous 30 days"}
                :default_segment {:id segment-id :name "Big orders"}}
               (:new_query_rule (get-fields! (mt/id :orders))))))))
  (testing "a Table with no rule shows none, and the rule adds no app DB statement"
    (is (not (contains? (get-fields! (mt/id :products)) :new_query_rule)))
    (let [statements #(t2/with-call-count [call-count]
                        (get-fields! (mt/id :products))
                        (call-count))]
      (statements)
      (is (= (mt/with-dynamic-fn-redefs [tools.browse/attach-new-query-rules identity]
               (statements))
             (statements))))))

;;; ---------------------------------------------------- Agent API -----------------------------------------------------

(defmacro ^:private with-agent-api [& body]
  `(mt/with-temporary-setting-values [~'deprecated-agent-api-enabled? true]
     ~@body))

(deftest ^:synchronized agent-api-default-filter-test
  (with-agent-api
    (do-with-orders-rule!
     past-30-days
     (fn [_segment-id]
       (testing "/v2/construct-query adds the default of the required filter and no segment"
         (let [encoded (:query (mt/user-http-request :rasta :post 200 "agent/v2/construct-query"
                                                     {:query (orders-query)}))
               query   (json/decode+kw (u/decode-base64 encoded))]
           (is (=? (default-filters)
                   (lib/filters (lib/query (lib-be/application-database-metadata-provider (mt/id)) query))))))
       (testing "/v2/query runs it"
         (is (=? {:status "completed"}
                 (mt/user-http-request :rasta :post 202 "agent/v2/query" {:query (orders-query)}))))))))

(deftest ^:synchronized agent-api-no-default-value-test
  (with-agent-api
    (do-with-orders-rule!
     nil
     (fn [_segment-id]
       (testing "with no default value /v2/query returns what is missing"
         (is (=? {:status "failed"
                  :error  violation-message}
                 (mt/user-http-request :rasta :post 400 "agent/v2/query" {:query (orders-query)}))))
       (testing "a query with a filter on created_at runs"
         (is (=? {:status "completed"}
                 (mt/user-http-request :rasta :post 202 "agent/v2/query"
                                       {:query (orders-query (created-at-filter))}))))))))

(deftest ^:synchronized agent-api-read-resource-test
  (with-agent-api
    (do-with-orders-rule!
     nil
     (fn [segment-id]
       (testing "the Table details show the rule, as JSON and in the text the agent reads"
         (let [{:keys [resources output]} (mt/user-http-request :rasta :post 200 "agent/v1/read-resource"
                                                                {:uris [(str "metabase://table/" (mt/id :orders))]})
               note (str "Queries on this table must filter on the field \"Created At\" (id "
                         (mt/id :orders :created_at) "). There is no default value, so add a filter on it yourself. "
                         "New queries on this table start with the segment \"Big orders\" (id " segment-id "): add it, "
                         "and leave it out only when the user asks for all rows.")]
           (is (=? {:note            note
                    :required_filter {:field_id (mt/id :orders :created_at)}
                    :default_segment {:id segment-id}}
                   (get-in (first resources) [:content :structured-output :new_query_rule])))
           (is (str/includes? output note))))))))

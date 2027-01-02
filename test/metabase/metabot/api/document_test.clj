(ns metabase.metabot.api.document-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.config :as metabot.config]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.self.openrouter :as openrouter]
   [metabase.metabot.test-util :as mut]
   [metabase.metabot.tools.search :as tools.search]
   [metabase.metabot.tools.sql.create :as create-sql-query-tools]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.query-processor :as qp]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(def ^:private test-provider "openrouter/anthropic/claude-haiku-4-5")

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest generate-content-backwards-compatible-route-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                (fn [_]
                                  (mut/mock-llm-response
                                   [{:type :start :id "msg-1"}
                                    {:type :text :text "No chart available"}
                                    {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                     :model "test-model" :id "msg-1"}]))]
      (is (= {:draft_card nil
              :description nil
              :error "No chart available"}
             (mt/user-http-request :crowberto
                                   :post 200 "metabot/document/generate-content"
                                   {:instructions "Show me sales data"}))))))

(deftest generate-content-turn-event-names-the-prompt-test
  (testing "a document generation turn has no message row; its agent_turn_finished event carries the prompt fingerprint"
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                  (fn [_]
                                    (mut/mock-llm-response
                                     [{:type :start :id "msg-1"}
                                      {:type :text :text "No chart available"}]))]
        (snowplow-test/with-fake-snowplow-collector
          (mt/user-http-request :crowberto :post 200 "metabot/document/generate-content"
                                {:instructions "Show me sales data"})
          (is (=? [{"source"        "document_generate_content"
                    "event_details" {"prompt_template"         "document-generate-content.selmer"
                                     "prompt_template_hash"    #"[0-9a-f]{64}"
                                     "tools_hash"              #"[0-9a-f]{64}"
                                     "tool_names"              #(and (seq %) (= % (sort %)))
                                     "has_custom_instructions" false}}]
                  (->> (snowplow-test/pop-event-data-and-user-id!)
                       (map :data)
                       (filter #(= "agent_turn_finished" (get % "event")))))))))))

(deftest generate-content-permission-denied-body-test
  (testing "the 403 body is the message and error code alone, not a map carrying a stack trace"
    (binding [scope/*current-user-metabot-permissions* {:permission/metabot             :yes
                                                        :permission/metabot-other-tools :no}]
      (is (= {:message    "You do not have permission to use the document-generate-content assistant."
              :error-code "permission_denied"}
             (mt/user-http-request :rasta
                                   :post 403 "metabot/document/generate-content"
                                   {:instructions "Show me sales data"}))))))

(deftest generate-content-free-limit-body-test
  (testing "the 402 body is the message and error code alone, not a map carrying a stack trace"
    (mt/with-dynamic-fn-redefs [metabot.usage/managed-free-limit-reached? (constantly true)]
      (is (= {:message    "You've used all of your included AI service tokens. To keep using AI features, end your trial early and start your subscription, or add your own AI provider API key."
              :error-code "metabase_ai_managed_locked"}
             (mt/user-http-request :crowberto
                                   :post 402 "metabot/document/generate-content"
                                   {:instructions "Show me sales data"}))))))

(deftest generate-content-prometheus-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (mt/with-prometheus-system! [_ system]
      (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                  (fn [_]
                                    (mut/mock-llm-response
                                     [{:type :start :id "msg-1"}
                                      {:type :text :text "No chart available"}
                                      {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                       :model "anthropic/claude-haiku-4-5" :id "msg-1"}]))]
        (mt/user-http-request :crowberto
                              :post 200 "metabot/document/generate-content"
                              {:instructions "Show me sales data"}))
      (is (== 1 (mt/metric-value system :metabase-metabot/agent-requests
                                 {:profile-id "document-generate-content"})))
      (is (== 1 (:sum (mt/metric-value system :metabase-metabot/agent-iterations
                                       {:profile-id "document-generate-content"}))))
      (is (== 1 (mt/metric-value system :metabase-metabot/llm-requests
                                 {:model "openrouter/anthropic/claude-haiku-4-5" :source "agent" :provider "openrouter"})))
      (is (== 100 (mt/metric-value system :metabase-metabot/llm-input-tokens
                                   {:model "openrouter/anthropic/claude-haiku-4-5" :source "agent" :provider "openrouter"})))
      (is (== 20 (mt/metric-value system :metabase-metabot/llm-output-tokens
                                  {:model "openrouter/anthropic/claude-haiku-4-5" :source "agent" :provider "openrouter"}))))))

(defn- create-sql-query-stub
  "A stand-in for [[create-sql-query-tools/create-sql-query]] that accepts the SQL and returns `query`, an MBQL 5 native
  query as the tool returns one."
  [query]
  (fn [_]
    {:validation-result {:valid? true, :dialect "h2"}
     :action-result     {:query-id "q-1" :query query}}))

(deftest generate-content-tool-call-produces-draft-card-test
  (testing "a document_construct_sql_chart tool call round trip produces a :draft_card (#73690)"
    ;; resolve the test database *before* process-query gets redefed below, so DB sync (which
    ;; itself calls process-query) isn't affected by the mock
    (let [db-id (mt/id)
          query (lib/native-query (mt/metadata-provider) "SELECT COUNT(*) FROM ORDERS")]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query (create-sql-query-stub query)
                                    qp/process-query (fn [_] nil)
                                    openrouter/openrouter
                                    (let [call-count (atom 0)]
                                      (fn [_]
                                        (if (= 1 (swap! call-count inc))
                                          (mut/mock-llm-response
                                           [{:type      :tool-input
                                             :id        "t1"
                                             :function  "document_construct_sql_chart"
                                             :arguments {:database_id  db-id
                                                         :name         "Orders by day"
                                                         :description  "Count of orders"
                                                         :analysis     "Simple count"
                                                         :approach     "Direct SQL"
                                                         :sql          "SELECT COUNT(*) FROM ORDERS"
                                                         :viz_settings {:chart_type "bar"}}}])
                                          (mut/mock-llm-response
                                           [{:type :text :text "Chart created"}]))))]
          (let [response (mt/user-http-request :crowberto
                                               :post 200 "metabot/document/generate-content"
                                               {:instructions "chart it"})]
            (is (=? {:error      nil
                     :draft_card {:name          "Orders by day"
                                  :database_id   db-id
                                  :dataset_query {:database db-id
                                                  :stages   [{:native "SELECT COUNT(*) FROM ORDERS"}]}}}
                    response))))))))

(defn- scripted-llm
  "A stand-in for `openrouter/openrouter` that records each request in the `requests` atom and answers the nth request
  with the nth entry of `responses`, then with a text reply."
  [requests responses]
  (fn [request]
    (let [n (count (swap! requests conj request))]
      (mut/mock-llm-response
       (get responses (dec n) [{:type :text :text "Chart created"}])))))

(defn- input-includes?
  "Whether some string in the input of the LLM `request` includes `text`."
  [request text]
  (some #(and (string? %) (str/includes? % text))
        (tree-seq coll? seq (:input request))))

(deftest generate-content-model-chart-round-trip-test
  (testing "the model loads the query skills, then charts a model by its column names"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card model {:type          :model
                                        :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
        (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                           llm-metabot-provider test-provider]
          (let [requests  (atom [])
                responses [[{:type      :tool-input
                             :id        "t1"
                             :function  "load_skill"
                             :arguments {:ids ["construct-notebook-query-core" "construct-notebook-query-advanced"]}}]
                           [{:type      :tool-input
                             :id        "t2"
                             :function  "document_construct_model_chart"
                             :arguments {:name         "Orders by month"
                                         :description  "Count of orders per month."
                                         :query        {"lib/type" "mbql/query"
                                                        "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                                     "source-card" (:entity_id model)
                                                                     "aggregation" [["count" {}]]
                                                                     "breakout"    [["field" {"temporal-unit" "month"}
                                                                                     "CREATED_AT"]]}]}
                                         :viz_settings {:chart_type "line"}}}]]]
            (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                        (scripted-llm requests responses)]
              (let [response (mt/user-http-request :crowberto
                                                   :post 200 "metabot/document/generate-content"
                                                   {:instructions "Chart orders by month"})
                    [first-request second-request] @requests]
                (is (some #{"load_skill"} (map :tool-name (:tools first-request))))
                (is (input-includes? second-request "<skill id=\"construct-notebook-query-advanced\">")
                    "the skill body reaches the model before it writes the query")
                (is (=? {:error      nil
                         :draft_card {:name          "Orders by month"
                                      :display       "line"
                                      :database_id   (mt/id)
                                      :dataset_query {:stages [{:source-card (:id model)}]}}}
                        response))))))))))

(defn- discovery-then-chart-llm
  "A stand-in for `openrouter/openrouter` that records each request in `requests`. It answers the first request with a
  call to the discovery tool that the request offers, the second with a chart on the model `model`, and later ones
  with a text reply."
  [requests model]
  (fn [request]
    (let [n          (count (swap! requests conj request))
          tool-names (set (map :tool-name (:tools request)))]
      (mut/mock-llm-response
       (case n
         1 [(if (contains? tool-names "search")
              {:type :tool-input :id "t1" :function "search" :arguments {:keyword_queries ["orders"]}}
              {:type :tool-input :id "t1" :function "list_available_data_sources" :arguments {}})]
         2 [{:type      :tool-input
             :id        "t2"
             :function  "document_construct_model_chart"
             :arguments {:name         "Orders count"
                         :description  "Count of orders."
                         :query        {"lib/type" "mbql/query"
                                        "stages"   [{"lib/type"    "mbql.stage/mbql"
                                                     "source-card" (:entity_id model)
                                                     "aggregation" [["count" {}]]}]}
                         :viz_settings {:chart_type "scalar"}}}]
         [{:type :text :text "Chart created"}])))))

(deftest generate-content-offers-a-bounded-discovery-tool-test
  (testing (str "the model finds a source with a search in the Metabot's collection, not with a list of every source "
                "(BOT-2560)")
    (let [mp (mt/metadata-provider)]
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {c-id :id} {:name "Document bot scope"}
                       :model/Collection {other-id :id} {:name "Document bot elsewhere"}
                       :model/Card model-a {:type          :model
                                            :name          "Orders model"
                                            :collection_id c-id
                                            :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                       :model/Card model-u {:type          :model
                                            :name          "Zebra feed log"
                                            :description   nil
                                            :collection_id c-id
                                            :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                       :model/Card model-b {:type          :model
                                            :name          "Orders elsewhere"
                                            :collection_id other-id
                                            :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}]
          (search.tu/sync-reindex!)
          (mt/with-temp-vals-in-db :model/Metabot (:id (metabot.config/resolve-metabot nil)) {:collection_id c-id}
            (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                               llm-metabot-provider test-provider]
              (let [requests (atom [])]
                (mt/with-dynamic-fn-redefs [openrouter/openrouter (discovery-then-chart-llm requests model-a)]
                  (let [response                         (mt/user-http-request
                                                          :crowberto :post 200 "metabot/document/generate-content"
                                                          {:instructions "Chart the number of orders"})
                        [first-request second-request]   @requests
                        first-tools                      (set (map :tool-name (:tools first-request)))]
                    (testing "the profile offers a search, not the list"
                      (is (contains? first-tools "search"))
                      (is (not (contains? first-tools "list_available_data_sources"))))
                    (testing "the discovery result holds the matching model, and not every model in scope"
                      (is (input-includes? second-request (str "metabase://model/" (:id model-a))))
                      (is (not (input-includes? second-request (:name model-u)))))
                    (testing "the discovery result holds no model outside the Metabot's collection"
                      (is (not (input-includes? second-request (:name model-b)))))
                    (is (=? {:error      nil
                             :draft_card {:name          "Orders count"
                                          :dataset_query {:stages [{:source-card (:id model-a)}]}}}
                            response))))))))))))

(deftest generate-content-sql-chart-without-mention-test
  (testing "without an @-mentioned database, the model chooses the database for a SQL chart"
    (let [db-id (mt/id)]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (let [requests  (atom [])
              responses [[{:type      :tool-input
                           :id        "t1"
                           :function  "document_schema_collect"
                           :arguments {:database_id db-id}}]
                         [{:type      :tool-input
                           :id        "t2"
                           :function  "document_construct_sql_chart"
                           :arguments {:database_id  db-id
                                       :name         "Orders count"
                                       :description  "Count of orders"
                                       :analysis     "Simple count"
                                       :approach     "Direct SQL"
                                       :sql          "SELECT COUNT(*) FROM ORDERS"
                                       :viz_settings {:chart_type "scalar"}}}]]]
          (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                      (scripted-llm requests responses)]
            (is (=? {:error      nil
                     :draft_card {:name        "Orders count"
                                  :database_id db-id}}
                    (mt/user-http-request :crowberto
                                          :post 200 "metabot/document/generate-content"
                                          {:instructions "Chart the number of orders"})))
            (is (= 2 (count @requests)))
            (is (input-includes? (second @requests) "The database has this schema")
                "the schema of the chosen database reaches the model before it writes the SQL")))))))

(deftest generate-content-failed-calls-error-test
  (testing "when a turn of failed calls ends without a chart, the error is not the text written for the model"
    (let [db-id       (mt/id)
          failed-call (fn []
                        [{:type      :tool-input
                          :id        (str (random-uuid))
                          :function  "document_construct_sql_chart"
                          :arguments {:database_id  db-id
                                      :name         "Orders"
                                      :description  "Count of orders"
                                      :analysis     "Simple count"
                                      :approach     "Direct SQL"
                                      :sql          "SELECT COUNT(*) FROM"
                                      :viz_settings {:chart_type "bar"}}}])]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (doseq [[ending later-response expected-calls error]
                [["by repeating the same failed call" (fn [_] (failed-call)) 3
                  "I stopped because the same step failed repeatedly. Try rephrasing your request."]
                 ["by reaching the step limit with different queries"
                  (fn [n] (assoc-in (failed-call) [0 :arguments :sql] (str "SELECT " n " FROM")))
                  21
                  "Metabot reached its step limit before it could finish. Try a more specific request."]
                 ["by returning nothing" (constantly []) 2
                  "Metabot could not complete this step."]]]
          (testing ending
            (let [calls (atom 0)]
              (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query
                                          (fn [_]
                                            {:validation-result {:valid?        false
                                                                 :dialect       "h2"
                                                                 :error-message "syntax error near FROM"}})
                                          openrouter/openrouter
                                          (fn [_]
                                            (let [n (swap! calls inc)]
                                              (mut/mock-llm-response (if (= 1 n) (failed-call) (later-response n)))))]
                (is (= {:draft_card  nil
                        :description nil
                        :error       error}
                       (mt/user-http-request :crowberto
                                             :post 200 "metabot/document/generate-content"
                                             {:instructions "chart it"})))
                (is (= expected-calls @calls))))))))))

(deftest generate-content-step-limit-reply-test
  (let [db-id       (mt/id)
        chart-query (lib/native-query (mt/metadata-provider) "SELECT COUNT(*) FROM ORDERS")
        read-call   [{:type      :tool-input
                      :function  "list_available_fields"
                      :arguments {:table_ids [] :model_ids [] :metric_ids []}}]
        chart-call  [{:type      :tool-input
                      :function  "document_construct_sql_chart"
                      :arguments {:database_id  db-id
                                  :name         "Orders by day"
                                  :description  "Count of orders"
                                  :analysis     "Simple count"
                                  :approach     "Direct SQL"
                                  :sql          "SELECT COUNT(*) FROM ORDERS"
                                  :viz_settings {:chart_type "bar"}}}]
        generate!   (fn [last-step-response after-limit-response]
                      (let [requests (atom [])]
                        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                                    (fn [request]
                                                      (let [n (count (swap! requests conj request))]
                                                        (mut/mock-llm-response
                                                         (cond
                                                           (< n 20)  (assoc-in read-call [0 :id] (str "t" n))
                                                           (= n 20)  (assoc-in last-step-response [0 :id] "t20")
                                                           :else     after-limit-response))))]
                          {:response (mt/user-http-request :crowberto
                                                           :post 200 "metabot/document/generate-content"
                                                           {:instructions "Chart revenue by customer segment"})
                           :requests @requests})))]
    (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                       llm-metabot-provider test-provider]
      (testing "a turn that reaches the step limit returns the reply of its last call, made with no tool use, as the
               error"
        (let [reply "No table that the orders link to holds a customer segment, so I couldn't chart revenue by it."
              {:keys [response requests]} (generate! read-call [{:type :text :text reply}])]
          (is (= {:draft_card nil :description nil :error reply} response))
          (is (= [21 "none"] [(count requests) (:tool_choice (last requests))]))))
      (testing "a chart made on the last step is the answer, with no call after it"
        (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query (create-sql-query-stub chart-query)
                                    qp/process-query (fn [_] nil)]
          (let [{:keys [response requests]} (generate! chart-call [{:type :text :text "Unexpected"}])]
            (is (=? {:error nil :draft_card {:name "Orders by day"}} response))
            (is (= 20 (count requests)))))))))

(deftest generate-content-internal-failure-error-test
  (testing "a failure inside Metabase while the chart query runs ends the turn with the generic error"
    (let [db-id (mt/id)
          query (lib/native-query (mt/metadata-provider) "SELECT COUNT(*) FROM ORDERS")
          calls (atom 0)]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (mt/with-dynamic-fn-redefs [create-sql-query-tools/create-sql-query (create-sql-query-stub query)
                                    qp/process-query mut/reject-app-db-lookup
                                    openrouter/openrouter
                                    (fn [_]
                                      (if (= 1 (swap! calls inc))
                                        (mut/mock-llm-response
                                         [{:type      :tool-input
                                           :id        "t1"
                                           :function  "document_construct_sql_chart"
                                           :arguments {:database_id  db-id
                                                       :name         "Orders"
                                                       :description  "Count of orders"
                                                       :analysis     "Simple count"
                                                       :approach     "Direct SQL"
                                                       :sql          "SELECT COUNT(*) FROM ORDERS"
                                                       :viz_settings {:chart_type "bar"}}}])
                                        (mut/mock-llm-response
                                         [{:type :text :text "Chart created"}])))]
          (is (= {:draft_card  nil
                  :description nil
                  :error       "Something went wrong."}
                 (mt/user-http-request :crowberto
                                       :post 200 "metabot/document/generate-content"
                                       {:instructions "chart it"})))
          (is (= 1 @calls)))))))

(deftest generate-content-mentioned-database-reaches-search-test
  (testing "a database that the client sends in `references` reaches the `search` tool as a database to rank first"
    (let [calls (atom 0)
          asked (atom nil)]
      (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                         llm-metabot-provider test-provider]
        (mt/with-dynamic-fn-redefs [tools.search/search (fn [opts] (reset! asked opts) [])
                                    openrouter/openrouter
                                    (fn [_]
                                      (mut/mock-llm-response
                                       (if (= 1 (swap! calls inc))
                                         [{:type      :tool-input
                                           :id        "t1"
                                           :function  "search"
                                           :arguments {:keyword_queries ["orders"]}}]
                                         [{:type :text :text "No chart"}])))]
          (mt/user-http-request :crowberto
                                :post 200 "metabot/document/generate-content"
                                {:instructions (format "chart orders of [Test data](database:%d)" (mt/id))
                                 :references   {(str "database:" (mt/id)) "Test data"}})
          (is (=? {:first-database-ids #{(mt/id)}} @asked)))))))

(deftest generate-content-snowplow-test
  (mt/with-temporary-setting-values [llm-providers        llm.tu/default-connections
                                     llm-metabot-provider test-provider]
    (binding [scope/*current-user-metabot-permissions* scope/all-yes-permissions]
      (let [rasta-id (mt/user->id :rasta)]
        (mt/with-dynamic-fn-redefs [openrouter/openrouter
                                    (fn [_]
                                      (mut/mock-llm-response
                                       [{:type :start :id "msg-1"}
                                        {:type :text :text "No chart available"}
                                        {:type :usage :usage {:promptTokens 100 :completionTokens 20}
                                         :model "anthropic/claude-haiku-4-5" :id "msg-1"}]))]
          (snowplow-test/with-fake-snowplow-collector
            (mt/user-http-request :rasta
                                  :post 200 "metabot/document/generate-content"
                                  {:instructions "Show me sales data"})
            (let [events       (snowplow-test/pop-event-data-and-user-id!)
                  token-events (filter #(contains? (:data %) "total_tokens") events)]
              (is (=? [{:user-id (str rasta-id)
                        :data    {"model_id"           "openrouter/anthropic/claude-haiku-4-5"
                                  "total_tokens"        120
                                  "prompt_tokens"       100
                                  "completion_tokens"   20
                                  "estimated_costs_usd" 0.0
                                  "duration_ms"         nat-int?
                                  "source"              "document_generate_content"
                                  "tag"                 "agent"}}]
                      token-events)))))))))

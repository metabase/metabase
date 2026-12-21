(ns metabase.metabot.tools.charts-test
  "Tests that the chart tools always emit a `generated_entity` card data part, and what the model reads when a call
   fails. The inline-vs-navigate decision now lives on the frontend, so the backend no longer branches on a
   capability."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.api-scope.core :as api-scope]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.metabot.agent.core :as agent]
   [metabase.metabot.agent.links :as links]
   [metabase.metabot.agent.memory :as memory]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.test-util :as test-util]
   [metabase.metabot.tools :as metabot.tools]
   [metabase.metabot.tools.charts :as charts]
   [metabase.metabot.tools.charts.create :as create-chart-tools]
   [metabase.metabot.tools.charts.edit :as edit-chart-tools]
   [metabase.metabot.tools.charts.fit :as fit]
   [metabase.metabot.tools.construct :as construct]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(def ^:private count-by-category
  (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
      (lib/aggregate (lib/count))
      (lib/breakout (meta/field-metadata :products :category))))

(defn- run-create-chart
  ([]
   (run-create-chart "bar"))
  ([chart-type]
   (let [memory (atom {:state {:queries {"q-1" count-by-category}}})]
     (binding [shared/*memory-atom* memory]
       (test-util/call-tool charts/create-chart-tool {:data_source  {:query_id "q-1"}
                                                      :viz_settings {:chart_type chart-type}
                                                      :title        "Orders by month"
                                                      :description  "Monthly count of orders."})))))

(deftest create-chart-generated-entity-test
  (testing "emits a single generated_entity card part"
    (let [result (run-create-chart)
          parts  (:data-parts result)
          entity (:data (first parts))]
      (is (= 1 (count parts)))
      (is (= "generated_entity" (:data-type (first parts))))
      (is (= "card" (:type entity)))
      (is (string? (:id entity)))
      (is (= "Orders by month" (:title entity)))
      (is (= "Monthly count of orders." (:description entity)))
      (is (= "bar" (:display entity)))
      (testing "embeds the query so the FE can run it"
        (is (= "q-1" (get-in entity [:query :id])))
        (is (some? (get-in entity [:query :query]))))
      (testing "keeps the query in structured-output so chart memory stores it for later edits"
        (is (= count-by-category (get-in result [:structured-output :query])))))))

(deftest chart-tools-keep-mbql5-temporal-filter-test
  (testing "the generated_entity part carries a during filter through JSON intact (BOT-1972)"
    (let [date  (meta/field-metadata :checkins :date)
          query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                    (lib/filter [:during {:lib/uuid (str (random-uuid))} (lib/ref date) "2026-07-01" :month]))
          state {:queries {"q-1" query}
                 :charts  {"c-1" {:chart_id               "c-1"
                                  :query_id               "q-1"
                                  :queries                [query]
                                  :visualization_settings {:chart_type :bar}}}}]
      (doseq [[tool-name run-tool] [["create_chart"
                                     #(test-util/call-tool charts/create-chart-tool {:data_source  {:query_id "q-1"}
                                                                                     :viz_settings {:chart_type "table"}
                                                                                     :title        "Check-ins in July"
                                                                                     :description  "Check-ins during July 2026."})]
                                    ["edit_chart"
                                     #(test-util/call-tool charts/edit-chart-tool {:chart_id         "c-1"
                                                                                   :new_viz_settings {:chart_type "table"}
                                                                                   :title            "Check-ins in July"
                                                                                   :description      "Check-ins during July 2026."})]]]
        (testing tool-name
          (let [result (binding [shared/*memory-atom* (atom {:state state})]
                         (run-tool))
                sent   (-> result (get-in [:data-parts 0 :data :query :query]) json/encode (json/decode true))]
            (is (= "mbql/query" (:lib/type sent)))
            (is (= (lib/filters query)
                   (-> sent lib/normalize :stages first :filters)))))))))

(deftest create-chart-new-chart-types-test
  (testing "the tool schema accepts newly added chart types"
    (doseq [chart-type ["treemap" "boxplot"]]
      (let [result (run-create-chart chart-type)]
        (is (= (keyword chart-type) (get-in result [:structured-output :chart-type])))
        (is (= chart-type (get-in result [:data-parts 0 :data :display])))))))

(deftest create-chart-query-keeps-date-filter-through-dataset-api-test
  (testing "POST /api/dataset, where the chart in the conversation sends its query, applies its date filter (BOT-1972)"
    (let [mp   (mt/metadata-provider)
          date (lib.metadata/field mp (mt/id :checkins :date))]
      (doseq [[filter-desc filter-clause]
              {"during"
               [:during {:lib/uuid (str (random-uuid))} (lib/ref date) "2014-07-01" :month]
               "between with absolute-datetime bounds"
               (lib/between date (lib/absolute-datetime "2014-07-01" :day) (lib/absolute-datetime "2014-07-31" :day))}]
        (testing filter-desc
          (let [query  (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                           (lib/filter filter-clause)
                           (lib/aggregate (lib/count)))
                result (binding [shared/*memory-atom* (atom {:state {:queries {"q-1" query}}})]
                         (test-util/call-tool charts/create-chart-tool {:data_source  {:query_id "q-1"}
                                                                        :viz_settings {:chart_type "scalar"}
                                                                        :title        "Check-ins in July 2014"
                                                                        :description  "Check-ins during July 2014."}))
                body   (-> result (get-in [:data-parts 0 :data :query :query]) json/encode json/decode)]
            (is (= (mt/first-row (mt/process-query query))
                   (mt/first-row (mt/user-http-request :crowberto :post 202 "dataset" body))))))))))

(deftest edit-chart-query-fallback-test
  (testing "edit_chart resolves the query from queries-state when chart memory has no query"
    (let [memory (atom {:state   {:queries {"q-1" count-by-category}
                                  :charts  {"c-1" {:chart_id "c-1"
                                                   :query_id "q-1"
                                                   :queries  [nil]
                                                   :visualization_settings {:chart_type :bar}}}}
                        :context {}})
          result (binding [shared/*memory-atom* memory]
                   (test-util/call-tool charts/edit-chart-tool {:chart_id         "c-1"
                                                                :new_viz_settings {:chart_type "pie"}
                                                                :title            "Orders by month"
                                                                :description      "Monthly count of orders."}))
          parts  (:data-parts result)
          entity (:data (first parts))]
      (is (= 1 (count parts)))
      (is (= "generated_entity" (:data-type (first parts))))
      (is (= (links/->frontend-query count-by-category) (get-in entity [:query :query])))
      (is (= "pie" (:display entity)))
      (testing "structured-output also carries the resolved query, not just data-parts"
        ;; Regression: edit-chart-tool's :query var (used for data-parts above) came
        ;; from queries-state, but edit-chart's :result — which becomes
        ;; structured-output and is what extract-charts stores into :charts state —
        ;; only looked at the chart's own (here empty) :queries, landing on nil.
        (is (= {:query-id "q-1" :query count-by-category}
               (select-keys (:structured-output result) [:query-id :query])))))))

(deftest edit-chart-after-query-edit-keeps-edited-query-test
  (testing "edit_chart uses the stored query, not the chart's older copy, after that query was edited"
    ;; The chart keeps a copy of its query. An SQL edit updates only the query, so the copy is stale. edit_chart
    ;; returns its query under `:query-id`, which the end-of-response memory update stores as that query.
    (let [edited  (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
                      (lib/aggregate (lib/count))
                      (lib/breakout (meta/field-metadata :products :vendor)))
          memory  (atom (-> {:state   {:queries {"q-1" count-by-category}
                                       :charts  {"c-1" {:chart_id               "c-1"
                                                        :query_id               "q-1"
                                                        :queries                [count-by-category]
                                                        :visualization_settings {:chart_type :bar}}}}
                             :context {}}
                            (memory/set-query "q-1" edited)))
          result  (binding [shared/*memory-atom* memory]
                    (test-util/call-tool charts/edit-chart-tool {:chart_id         "c-1"
                                                                 :new_viz_settings {:chart_type "pie"}
                                                                 :title            "Products by vendor"
                                                                 :description      "Count of products by vendor."}))
          chart-id (get-in result [:structured-output :chart-id])
          state    (:state (swap! memory #'agent/update-memory [{:type :tool-output :result result}]))]
      (is (=? {:structured-output {:query-id "q-1" :query edited}
               :data-parts        [{:data {:query {:query (links/->frontend-query edited)}}}]}
              result))
      (is (=? {:queries {"q-1" edited}
               :charts  {chart-id {:query_id "q-1" :queries [edited]}}}
              state)))))

(defn- invoke
  "Call the tool `tool-name` with `args` the way the agent loop does, in a conversation whose state is `state`. The
  profile offers both chart tools and `construct_notebook_query`, which the recovery steps name. Returns the result,
  or `{:output <the text the model reads> :error {:class :code}}` when the call fails."
  [tool-name args state]
  (let [entries (binding [scope/*current-user-scope* api-scope/unrestricted]
                  (metabot.tools/->entries [#'metabot.tools/create-chart-tool
                                            #'metabot.tools/edit-chart-tool
                                            #'metabot.tools/construct-notebook-query-tool]
                                           (atom {:state state})
                                           nil
                                           :internal))]
    ((:fn (get entries tool-name)) args)))

(def ^:private chart-args
  {:title "Orders by month" :description "Monthly count of orders."})

(deftest chart-tools-say-that-the-chart-is-not-saved-test
  (testing "the system prompt gives the link format, so a chart result keeps only its chart ID and the save rule"
    (let [state {:queries {"q-1" count-by-category}
                 :charts  {"c-1" {:chart_id               "c-1"
                                  :query_id               "q-1"
                                  :queries                [count-by-category]
                                  :visualization_settings {:chart_type :bar}}}}]
      (doseq [[tool-name args] [["create_chart" (assoc chart-args
                                                       :data_source  {:query_id "q-1"}
                                                       :viz_settings {:chart_type "bar"})]
                                ["edit_chart" (assoc chart-args
                                                     :chart_id         "c-1"
                                                     :new_viz_settings {:chart_type "pie"})]]]
        (testing tool-name
          (let [{:keys [output structured-output]} (invoke tool-name args state)
                [_ result instructions-text] (re-find #"(?s)<result>(.*)</result>\s*<instructions>\n(.*)\n</instructions>"
                                                      output)]
            (is (some? (:chart-id structured-output)))
            (is (str/includes? result (str (:chart-id structured-output))))
            (is (= instructions/not-saved-instruction instructions-text))
            (is (not (str/includes? output "[Chart](")))
            (is (not (str/includes? output "Chart created successfully")))))))))

(deftest create-chart-unknown-query-id-test
  (testing "a query ID that the conversation doesn't hold fails, and the model reads the query IDs that it does hold"
    (is (= {:output (str "Query \"q-9\" was not found. Available query IDs: \"q-1\".\n"
                         "Use an available query ID from this conversation.")
            :error  {:class :recoverable :code ::recoverable.common/unknown-query-id}}
           (invoke "create_chart"
                   (assoc chart-args :data_source {:query_id "q-9"} :viz_settings {:chart_type "bar"})
                   {:queries {"q-1" count-by-category}})))))

(deftest edit-chart-unknown-chart-id-test
  (let [chart (fn [chart-id] {:chart_id chart-id :query_id "q-1" :queries [count-by-category]})
        args  (assoc chart-args :chart_id "c-9" :new_viz_settings {:chart_type "pie"})
        steps ["To make a new chart, call `construct_notebook_query` and use the chart ID that it returns."
               "To chart a query from this conversation, call `create_chart` with its query ID."]]
    (testing "a chart ID that the conversation doesn't hold fails, and the model reads the chart IDs that it does hold"
      (is (= {:output (str/join "\n" (cons (str "No chart with ID \"c-9\" exists in this conversation."
                                                " The available chart IDs are c-1, c-2.")
                                           steps))
              :error  {:class :recoverable :code ::recoverable.common/unknown-chart-id}}
             (invoke "edit_chart" args {:charts {"c-2" (chart "c-2") "c-1" (chart "c-1")}}))))
    (testing "in a conversation without charts, the model reads how to make one"
      (is (= {:output (str/join "\n" (cons (str "No chart with ID \"c-9\" exists in this conversation."
                                                " No charts have been created in this conversation yet.")
                                           steps))
              :error  {:class :recoverable :code ::recoverable.common/unknown-chart-id}}
             (invoke "edit_chart" args {}))))))

(deftest edit-chart-unknown-chart-id-keeps-recovery-steps-test
  (let [steps    (str "To make a new chart, call `construct_notebook_query` and use the chart ID that it returns.\n"
                      "To chart a query from this conversation, call `create_chart` with its query ID.")
        charts   (fn [ids]
                   {:charts (into {}
                                  (map (fn [id] [id {:chart_id id :query_id "q-1" :queries [count-by-category]}]))
                                  ids)})
        uuids    (map #(format "%08d-0000-4000-8000-000000000000" %) (range 120))
        long-id  (apply str (repeat 4100 "x"))
        output   (fn [chart-id state]
                   (:output (invoke "edit_chart"
                                    (assoc chart-args :chart_id chart-id :new_viz_settings {:chart_type "pie"})
                                    state)))]
    (testing "with more than 30 charts, the error lists the first 30 and counts the rest"
      (is (= (str "No chart with ID \"c-9\" exists in this conversation. The available chart IDs are "
                  (str/join ", " (take 30 uuids)) " and 90 more.\n"
                  steps)
             (output "c-9" (charts uuids)))))
    (testing "a long chart ID is cut to its first 100 characters"
      (is (= (str "No chart with ID \"" (subs long-id 0 100) "\" exists in this conversation."
                  " No charts have been created in this conversation yet.\n"
                  steps)
             (output long-id {}))))
    (testing "the recovery steps still fit when every chart ID is long"
      (is (str/ends-with? (output long-id (charts (map #(str % long-id) (range 120))))
                          (str " and 90 more.\n" steps))))))

(deftest construct-notebook-query-unknown-chart-type-test
  (testing "construct_notebook_query refuses a chart type that Metabot can't create before it runs the query"
    (let [ran? (atom false)]
      (mt/with-dynamic-fn-redefs [construct/execute-representations-query (fn [& _] (reset! ran? true))]
        (is (= {:output (str "Invalid tool arguments: `visualization.chart_type` should be either "
                             "\"table\", \"bar\", \"line\", \"pie\", \"sunburst\", \"treemap\", \"boxplot\", "
                             "\"area\", \"combo\", \"row\", \"pivot\", \"scatter\", \"waterfall\", \"sankey\", "
                             "\"scalar\", \"smartscalar\", \"gauge\", \"progress\", \"funnel\", \"object\" or "
                             "\"map\"; received a string.")
                :error  {:class :validation :code :invalid-arguments}}
               (invoke "construct_notebook_query"
                       (assoc chart-args
                              :query         {:lib/type "mbql/query" :stages []}
                              :visualization {:chart_type "histogram"})
                       {}))))
      (is (false? @ran?)))))

(deftest chart-tools-incompatible-chart-type-test
  (let [orders-count (lib/aggregate (lib/query meta/metadata-provider (meta/table-metadata :orders)) (lib/count))
        failure      (fn [& message]
                       {:output (str (apply str message)
                                     "\nTo keep this chart type, call `construct_notebook_query` with a query that "
                                     "returns the columns it needs.")
                        :error  {:class :recoverable :code ::fit/incompatible-chart-type}})
        line-failure (failure "Chart type \"line\" can't show this query's columns. It needs 1 or 2 columns to group "
                              "by and at least 1 number to measure. The query returns 1 column: 0 to group by and 1 "
                              "number to measure. Chart types that fit these columns: table, scalar, gauge, progress, "
                              "object.")]
    (testing "create_chart fails on a chart type that can't show the query's columns, and names the ones that can"
      (is (= line-failure
             (invoke "create_chart"
                     (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type "line"})
                     {:queries {"q-1" orders-count}}))))
    (testing "edit_chart checks a chart that the user is viewing, whose query arrives as MBQL 4"
      (is (= line-failure
             (invoke "edit_chart"
                     (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type "line"})
                     {:charts {"c-1" {:chart_id "c-1"
                                      :query_id "c-1"
                                      :queries  [{:database (mt/id)
                                                  :type     "query"
                                                  :query    {:source-table (mt/id :orders)
                                                             :aggregation  [["count"]]}}]}}}))))
    (testing "edit_chart checks the new chart type against the query of the chart that it edits"
      (is (= (failure "Chart type \"scalar\" can't show this query's columns. It needs a first column that isn't a "
                      "breakout, since it shows that column's first value. The query returns 2 columns: 1 to group by "
                      "and 1 number to measure. Chart types that fit these columns: "
                      "table, bar, line, pie, treemap, boxplot, area, combo, row, pivot, scatter, waterfall, progress, "
                      "funnel, object.")
             (invoke "edit_chart"
                     (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type "scalar"})
                     {:charts {"c-1" {:chart_id "c-1" :query_id "q-1" :queries [count-by-category]}}}))))
    (testing "a number chart of categories with more than 100 orders would show a category, the first stage's breakout"
      (let [by-category (-> (lib/aggregate (lib/query meta/metadata-provider (meta/table-metadata :products)) (lib/count))
                            (lib/breakout (meta/field-metadata :products :category))
                            lib/append-stage)
            query       (lib/filter by-category
                                    (lib/> (m/find-first #(= "count" (:name %)) (lib/filterable-columns by-category)) 100))]
        (is (= (failure "Chart type \"scalar\" can't show this query's columns. It needs a first column that isn't "
                        "a breakout, since it shows that column's first value. The query returns 2 columns: 1 to group "
                        "by and 1 number to measure. Chart types that fit these columns: table, bar, line, pie, "
                        "treemap, boxplot, area, combo, row, scatter, waterfall, progress, funnel, object.")
               (invoke "create_chart"
                       (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type "scalar"})
                       {:queries {"q-1" query}})))))
    (testing "a scatter error counts what the scatter check counts, so the model sees which column is one too many"
      (is (= (failure "Chart type \"scatter\" can't show this query's columns. It needs 1 number to measure and 1 "
                      "or 2 columns to plot it against, counting the number itself, or 2 or 3 numbers to measure. The "
                      "query returns 3 columns: 1 number to measure and 3 columns to plot against, counting the number "
                      "to measure. Chart types that fit these columns: table, bar, line, pie, treemap, boxplot, area, "
                      "combo, row, sankey, scalar, progress, object.")
             (invoke "create_chart"
                     (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type "scatter"})
                     {:queries {"q-1" (lib/with-fields (lib/query meta/metadata-provider (meta/table-metadata :products))
                                        [(meta/field-metadata :products :category)
                                         (meta/field-metadata :products :vendor)
                                         (meta/field-metadata :products :price)])}}))))
    (testing "construct_notebook_query checks its chart type against the query that it builds"
      (mt/with-dynamic-fn-redefs [construct/execute-representations-query
                                  (fn [_ & _]
                                    {:structured-output {:query-id "q-1" :query orders-count :result-columns []}})]
        (is (= (failure "Chart type \"pie\" can't show this query's columns. It needs 1 to 3 columns to group by "
                        "and at least 1 number to measure. The query returns 1 column: 0 to group by and 1 number "
                        "to measure. Chart types that fit these columns: table, scalar, gauge, progress, object.")
               (invoke "construct_notebook_query"
                       (assoc chart-args
                              :query         {:lib/type "mbql/query" :stages []}
                              :visualization {:chart_type "pie"})
                       {})))))))

(deftest single-value-charts-of-several-aggregations-test
  (testing "scalar and gauge charts show the first column of a one-row result, so several aggregations fit"
    (let [count-and-sum (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                            (lib/aggregate (lib/count))
                            (lib/aggregate (lib/sum (meta/field-metadata :orders :total))))]
      (doseq [chart-type ["scalar" "gauge"]]
        (testing chart-type
          (is (=? {:data-parts [{:data {:display chart-type}}]}
                  (invoke "create_chart"
                          (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type chart-type})
                          {:queries {"q-1" count-and-sum}})))
          (is (=? {:data-parts [{:data {:display chart-type}}]}
                  (invoke "edit_chart"
                          (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type chart-type})
                          {:charts {"c-1" {:chart_id "c-1" :query_id "q-1" :queries [count-and-sum]}}}))))))))

(deftest month-of-year-sankey-test
  (testing "a month of the year comes back as a number, so a sankey chart can flow from a category to it"
    (testing "for a chart that the user is viewing, whose query arrives as MBQL 4"
      (is (=? {:data-parts [{:data {:display "sankey"}}]}
              (invoke "edit_chart"
                      (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type "sankey"})
                      {:charts {"c-1" {:chart_id "c-1"
                                       :query_id "c-1"
                                       :queries  [{:database (mt/id)
                                                   :type     "query"
                                                   :query    {:source-table (mt/id :products)
                                                              :aggregation  [["count"]]
                                                              :breakout     [["field" (mt/id :products :category) nil]
                                                                             ["field" (mt/id :products :created_at)
                                                                              {:temporal-unit "month-of-year"}]]}}]}}}))))
    (testing "for a query that construct_notebook_query builds"
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name (:name (mt/db))]
          (is (=? {:data-parts [{:data {:display "sankey"}}]}
                  (invoke "construct_notebook_query"
                          (assoc chart-args
                                 :query         {:lib/type "mbql/query"
                                                 :stages   [{:lib/type     "mbql.stage/mbql"
                                                             :source-table [db-name "PUBLIC" "PRODUCTS"]
                                                             :aggregation  [["count" {}]]
                                                             :breakout     [["field" {} [db-name "PUBLIC" "PRODUCTS" "CATEGORY"]]
                                                                            ["field" {"temporal-unit" "month-of-year"}
                                                                             [db-name "PUBLIC" "PRODUCTS" "CREATED_AT"]]]}]}
                                 :visualization {:chart_type "sankey"})
                          {}))))))))

(deftest smartscalar-with-a-date-aggregation-test
  (testing "a trend groups by its one date, and a date aggregation beside the number to measure isn't a second grouping"
    (let [created-at (meta/field-metadata :orders :created-at)
          query      (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                         (lib/aggregate (lib/count))
                         (lib/aggregate (lib/max created-at))
                         (lib/breakout (lib/with-temporal-bucket created-at :month)))]
      (is (=? {:data-parts [{:data {:display "smartscalar"}}]}
              (invoke "create_chart"
                      (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type "smartscalar"})
                      {:queries {"q-1" query}})))
      (is (=? {:data-parts [{:data {:display "smartscalar"}}]}
              (invoke "edit_chart"
                      (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type "smartscalar"})
                      {:charts {"c-1" {:chart_id "c-1" :query_id "q-1" :queries [query]}}})))
      (mt/with-current-user (mt/user->id :crowberto)
        (let [db-name    (:name (mt/db))
              created-at [db-name "PUBLIC" "ORDERS" "CREATED_AT"]]
          (is (=? {:data-parts [{:data {:display "smartscalar"}}]}
                  (invoke "construct_notebook_query"
                          (assoc chart-args
                                 :query         {:lib/type "mbql/query"
                                                 :stages   [{:lib/type     "mbql.stage/mbql"
                                                             :source-table [db-name "PUBLIC" "ORDERS"]
                                                             :aggregation  [["count" {}] ["max" {} ["field" {} created-at]]]
                                                             :breakout     [["field" {"temporal-unit" "month"} created-at]]}]}
                                 :visualization {:chart_type "smartscalar"})
                          {}))))))))

(deftest chart-tools-undeclared-failure-test
  (testing "a failure that no error declares is `:internal`, so its text never reaches the model"
    (mt/with-dynamic-fn-redefs [create-chart-tools/create-chart (fn [_] (throw (ex-info "boom" {})))
                                edit-chart-tools/edit-chart     (fn [_] (throw (ex-info "boom" {})))]
      (is (=? {:error {:class :unrecoverable :code :internal}}
              (invoke "create_chart"
                      (assoc chart-args :data_source {:query_id "q-1"} :viz_settings {:chart_type "bar"})
                      {:queries {"q-1" count-by-category}})))
      (is (=? {:error {:class :unrecoverable :code :internal}}
              (invoke "edit_chart"
                      (assoc chart-args :chart_id "c-1" :new_viz_settings {:chart_type "pie"})
                      {}))))))

(deftest ^:parallel edit-chart-description-keeps-must-stay-text-test
  (testing "The description of `edit_chart` says what cannot change and what to keep."
    (let [description (:description (tools.core/declaration metabot.tools/edit-chart-tool))]
      (doseq [text ["Only these can be set"
                    "not the data, colors or labels"
                    "The result is a new chart without the old chart's custom colors or settings"
                    "Keep the chart's title and description"
                    "if the chart is saved"]]
        (testing text
          (is (str/includes? description text)))))))

;;; ------------------------------------------- Column formats ---------------------------------------------------

(def ^:private rating-rate-by-category
  "A count and a rate, the average rating over 5, by category."
  (-> (lib/query meta/metadata-provider (meta/table-metadata :products))
      (lib/aggregate (lib/count))
      (lib/aggregate (lib/with-expression-name
                       (lib// (lib/avg (meta/field-metadata :products :rating)) 5)
                       "rating_rate"))
      (lib/breakout (meta/field-metadata :products :category))))

(def ^:private rate-key "[\"name\",\"rating_rate\"]")

(deftest create-chart-column-formats-test
  ;; Working out a query's columns needs a user who may run it, and an admin may run this mock database's.
  (mt/with-test-user :crowberto
    (testing "create_chart gives the chart the column settings of its formats, and leaves the other columns alone"
      (let [memory (atom {:state {:queries {"q-1" rating-rate-by-category}}})
            result (binding [shared/*memory-atom* memory]
                     (test-util/call-tool charts/create-chart-tool
                                          {:data_source  {:query_id "q-1"}
                                           :viz_settings {:chart_type "bar"
                                                          :columns    [{:column "rating_rate" :format "percent"
                                                                        :decimals 1}]}
                                           :title        "Rating by category"
                                           :description  "Average rating over 5 by category."}))
            settings {rate-key {:number_style "percent" :decimals 1}}]
        (testing "in the chart the user is shown"
          (is (=? {:data-parts [{:data {:display                "bar"
                                        :visualization_settings {:column_settings settings}}}]}
                  result)))
        (testing "in the structured output that chart memory is made from"
          (is (=? {:structured-output {:column-settings settings
                                       :title           "Rating by category"}}
                  result)))
        (testing "in what the model reads"
          (is (str/includes? (:output result)
                             "Column formats: [{\"column\":\"rating_rate\",\"format\":\"percent\",\"decimals\":1}]")))))))

(deftest create-chart-without-column-formats-test
  (testing "a chart without formats has no visualization settings, as before"
    (let [entity (get-in (run-create-chart) [:data-parts 0 :data])]
      (is (not (contains? entity :visualization_settings))))))

(defn- formatted-chart-state
  "Conversation state with the chart `c-1` of [[rating-rate-by-category]], drawn as bars with its rate as a percent to
  2 places and its count with no decimals."
  []
  {:queries {"q-1" rating-rate-by-category}
   :charts  {"c-1" {:chart_id               "c-1"
                    :query_id               "q-1"
                    :queries                [rating-rate-by-category]
                    :title                  "Rating by category"
                    :description            "Average rating over 5 by category."
                    :visualization_settings {:chart_type      :bar
                                             :column_settings {rate-key                {:number_style "percent"
                                                                                        :decimals     2}
                                                               "[\"name\",\"count\"]" {:decimals 0}}}}}})

(deftest edit-chart-formatting-only-test
  ;; Working out a query's columns needs a user who may run it, and an admin may run this mock database's.
  (mt/with-test-user :crowberto
    (testing "an edit of one setting of one column keeps the chart type, the title, the description and other settings"
      (let [memory   (atom {:state (formatted-chart-state) :context {}})
            result   (binding [shared/*memory-atom* memory]
                       (test-util/call-tool charts/edit-chart-tool
                                            {:chart_id         "c-1"
                                             :new_viz_settings {:columns [{:column "rating_rate" :decimals 1}]}}))
            settings {rate-key                {:number_style "percent" :decimals 1}
                      "[\"name\",\"count\"]" {:decimals 0}}
            chart-id (get-in result [:structured-output :chart-id])]
        (is (=? {:data-parts        [{:data {:display                "bar"
                                             :title                  "Rating by category"
                                             :description            "Average rating over 5 by category."
                                             :visualization_settings {:column_settings settings}
                                             :query                  {:query (links/->frontend-query
                                                                              rating-rate-by-category)}}}]
                 :structured-output {:chart-type      :bar
                                     :column-settings settings}}
                result))
        (testing "the edited chart is a new chart, and the old one is kept as it was"
          (is (not= "c-1" chart-id))
          (let [state (:state (swap! memory #'agent/update-memory [{:type :tool-output :result result}]))]
            (is (=? {:charts {chart-id {:title                  "Rating by category"
                                        :visualization_settings {:chart_type :bar :column_settings settings}}
                              "c-1"    (get-in (formatted-chart-state) [:charts "c-1"])}}
                    state))))))))

(deftest edit-chart-formatting-only-keeps-frontend-display-test
  (mt/with-test-user :crowberto
    (testing "a format-only edit of a chart whose type the frontend picks leaves the type to the frontend"
      (let [state  (-> (formatted-chart-state)
                       (assoc-in [:charts "c-1" :visualization_settings] {:chart_type nil}))
            result (binding [shared/*memory-atom* (atom {:state state :context {}})]
                     (test-util/call-tool charts/edit-chart-tool
                                          {:chart_id         "c-1"
                                           :new_viz_settings {:columns [{:column "rating_rate" :format "percent"}]}}))]
        (is (not (contains? (get-in result [:data-parts 0 :data]) :display)))
        (is (nil? (get-in result [:structured-output :chart-type])))))))

(deftest edit-chart-keeps-viewed-description-test
  (mt/with-test-user :crowberto
    (testing "an edit that gives no description keeps the description of a chart from the viewing context"
      (let [state  {:queries {"q-1" rating-rate-by-category}
                    :charts  {"c-1" {:chart_id     "c-1"
                                     :query_id     "q-1"
                                     :queries      [rating-rate-by-category]
                                     :chart_config {:title        "Ratings"
                                                    :description  "Average rating over 5 by category."
                                                    :display_type "bar"}}}}
            result (binding [shared/*memory-atom* (atom {:state state :context {}})]
                     (test-util/call-tool charts/edit-chart-tool
                                          {:chart_id         "c-1"
                                           :new_viz_settings {:columns [{:column "rating_rate" :format "percent"}]}}))]
        (is (=? {:data-parts [{:data {:display     "bar"
                                      :title       "Ratings"
                                      :description "Average rating over 5 by category."}}]}
                result))))))

(deftest edit-chart-type-only-keeps-column-formats-test
  (testing "a change of chart type alone keeps the column settings"
    (let [result (binding [shared/*memory-atom* (atom {:state (formatted-chart-state) :context {}})]
                   (test-util/call-tool charts/edit-chart-tool {:chart_id         "c-1"
                                                                :new_viz_settings {:chart_type "line"}
                                                                :title            "Rating by category, as lines"}))]
      (is (=? {:data-parts [{:data {:display                "line"
                                    :title                  "Rating by category, as lines"
                                    :visualization_settings {:column_settings
                                                             (get-in (formatted-chart-state)
                                                                     [:charts "c-1" :visualization_settings
                                                                      :column_settings])}}}]}
              result)))))

(deftest edit-chart-column-format-errors-test
  ;; Working out a query's columns needs a user who may run it, and an admin may run this mock database's.
  (mt/with-test-user :crowberto
    (let [state (formatted-chart-state)]
      (testing "an edit that changes nothing"
        (is (=? {:error {:class :recoverable :code ::edit-chart-tools/nothing-to-change}}
                (invoke "edit_chart" {:chart_id "c-1" :new_viz_settings {}} state))))
      (testing "a format of a column the results don't have"
        (is (=? {:error  {:class :recoverable :code :metabase.metabot.tools.charts.settings/unknown-column}
                 :output #"(?s).*Their columns are: .*\"count\", \"rating_rate\"\..*"}
                (invoke "edit_chart" {:chart_id         "c-1"
                                      :new_viz_settings {:columns [{:column "conversion" :format "percent"}]}}
                        state)))))))

(deftest construct-notebook-query-column-formats-test
  (testing "construct_notebook_query gives its chart the column settings of its formats"
    (mt/with-current-user (mt/user->id :crowberto)
      (let [table  [(:name (mt/db)) "PUBLIC" "VENUES"]
            query  {:lib/type "mbql/query"
                    :database (:name (mt/db))
                    :stages   [{:lib/type     "mbql.stage/mbql"
                                :source-table table
                                :aggregation  [["count" {}]
                                               ["/" {:name "price_rate" :display-name "price_rate"}
                                                ["sum" {} ["field" {} (conj table "PRICE")]]
                                                400]]}]}
            result (binding [shared/*memory-atom* (atom {:state {}})]
                     (test-util/call-tool construct/construct-notebook-query-tool
                                          {:query         query
                                           :visualization {:chart_type "table"
                                                           :columns    [{:column "price_rate" :format "percent"}]}
                                           :title         "Price rate"
                                           :description   "Total price over the most it could be."}))]
        (is (=? {:data-parts        [{:data {:visualization_settings
                                             {:column_settings {"[\"name\",\"price_rate\"]"
                                                                {:number_style "percent"}}}}}]
                 :structured-output {:column-settings {"[\"name\",\"price_rate\"]" {:number_style "percent"}}}}
                result))))))

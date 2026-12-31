(ns metabase.slackbot.query-test
  "Integration tests for ad-hoc query execution and visualization."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.render.core :as channel.render]
   [metabase.config.core :as config]
   [metabase.dynamic-goals.core :as dynamic-goals]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   ;; Tests redefine `process-query` here, not in `metabase.query-processor.core`: the core var is a potemkin copy.
   [metabase.query-processor :as qp]
   [metabase.slackbot.query :as slackbot.query]
   [metabase.test :as mt])
  (:import
   (java.awt.image BufferedImage)
   (java.io ByteArrayInputStream)
   (javax.imageio ImageIO)))

(set! *warn-on-reflection* true)

(defn- bytes->image
  "Parse PNG bytes into a BufferedImage. Returns nil if bytes are not a valid image."
  ^BufferedImage [^bytes b]
  (with-open [input-stream (ByteArrayInputStream. b)]
    (ImageIO/read input-stream)))

;;; ------------------------------------------------ Query Execution -------------------------------------------------

(deftest execute-adhoc-query-test
  (testing "execute-adhoc-query runs a query and returns results"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp      (mt/metadata-provider)
            query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                        (lib/limit 5))
            results (slackbot.query/execute-adhoc-query query)]
        (testing "returns query results with expected structure"
          (is (map? results))
          (is (contains? results :data))
          (is (contains? (:data results) :rows))
          (is (contains? (:data results) :cols)))
        (testing "returns correct number of rows"
          (is (= 5 (count (get-in results [:data :rows])))))))))

(deftest execute-adhoc-query-aggregation-test
  (testing "execute-adhoc-query handles aggregation queries"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp      (mt/metadata-provider)
            query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                        (lib/aggregate (lib/count))
                        (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))
            results (slackbot.query/execute-adhoc-query query)]
        (testing "returns aggregated results"
          (is (seq (get-in results [:data :rows]))))
        (testing "has correct columns for aggregation"
          (let [col-names (map :name (get-in results [:data :cols]))]
            (is (some #(re-find #"(?i)category" %) col-names))
            (is (some #(re-find #"(?i)count" %) col-names))))))))

(deftest execute-adhoc-query-required-filter-test
  (testing "execute-adhoc-query rejects a query with no filter on its Table's required field"
    (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                             {:required_filter_field_id (mt/id :orders :created_at)
                              :required_filter_set_at   (t/offset-date-time)}
      (mt/with-current-user (mt/user->id :rasta)
        (let [mp (mt/metadata-provider)]
          (is (=? {:status :failed
                   :error  "Queries on Orders need a filter on Created At."}
                  (slackbot.query/execute-adhoc-query
                   (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                       (lib/limit 5))))))))))

(deftest chart-query-runs-name-their-reply-test
  (testing "a chart's query run names the Metabot reply it belongs to in :info (BOT-2381)"
    (let [link {:metabot-conversation-id "0d3a6f0e-5f0b-4a53-8f2e-2f3c9b0f6f11"
                :metabot-message-id      42
                :metabot-rerun?          false}
          info (atom nil)
          mp   (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                    (lib/limit 1))]
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-dynamic-fn-redefs [qp/process-query (fn [query]
                                                       (reset! info (:info query))
                                                       {:status :completed, :data {:cols [], :rows []}})]
          (testing "an ad-hoc chart"
            (slackbot.query/execute-adhoc-query query (assoc link :card-id 1, :context :question))
            (is (= (assoc link :context :slackbot, :executed-by (mt/user->id :rasta))
                   (select-keys @info (concat (keys link) [:context :executed-by :card-id])))))
          (testing "a saved question"
            (slackbot.query/pulse-card-query-results {:id 7, :dataset_query query} link)
            (is (= (assoc link :context :pulse, :card-id 7)
                   (select-keys @info (concat (keys link) [:context :card-id])))))
          (testing "no link, no keys"
            (slackbot.query/execute-adhoc-query query)
            (is (= {} (select-keys @info (keys link))))))))))

;;; ------------------------------------------------ PNG Generation --------------------------------------------------

(deftest generate-adhoc-png-table-test
  (testing "generate-adhoc-png renders table visualization as PNG"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp      (mt/metadata-provider)
            query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                        (lib/limit 10))
            results (slackbot.query/execute-adhoc-query query)
            png     (#'slackbot.query/generate-adhoc-png results :table)
            image   (bytes->image png)]
        (testing "returns parseable PNG"
          (is (some? image)))
        (testing "image has reasonable dimensions"
          (is (< 100 (.getWidth image))))))))

(deftest generate-adhoc-png-bar-chart-test
  (testing "generate-adhoc-png renders bar chart visualization as PNG"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp      (mt/metadata-provider)
            query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                        (lib/aggregate (lib/count))
                        (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))
            results (slackbot.query/execute-adhoc-query query)
            png     (#'slackbot.query/generate-adhoc-png results :bar)
            image   (bytes->image png)]
        (testing "returns parseable PNG"
          (is (some? image)))))))

(deftest generate-adhoc-png-chart-with-report-timezone-test
  (testing "generate-adhoc-png renders a chart when a report timezone adds `:requested_timezone` to the results"
    (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
      (mt/with-current-user (mt/user->id :rasta)
        (let [mp      (mt/metadata-provider)
              query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                          (lib/aggregate (lib/count))
                          (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))
              results (slackbot.query/execute-adhoc-query query)]
          (is (= "US/Pacific" (get-in results [:data :requested_timezone])))
          (is (some? (bytes->image (#'slackbot.query/generate-adhoc-png results :bar)))))))))

(deftest generate-adhoc-png-chart-with-permissions-metadata-test
  (when config/ee-available?
    (testing "generate-adhoc-png renders a chart when EE permissions add `:download_perms` and `:is_sandboxed` to the results"
      (mt/with-premium-features #{:advanced-permissions :sandboxes}
        (mt/with-current-user (mt/user->id :rasta)
          (let [mp      (mt/metadata-provider)
                query   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                            (lib/aggregate (lib/count))
                            (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))
                results (slackbot.query/execute-adhoc-query query)]
            (is (= {:download_perms :full, :is_sandboxed false}
                   (select-keys (:data results) [:download_perms :is_sandboxed])))
            (is (some? (bytes->image (#'slackbot.query/generate-adhoc-png results :bar))))))))))

(deftest generate-adhoc-png-line-chart-test
  (testing "generate-adhoc-png renders line chart visualization as PNG"
    (mt/dataset test-data
      (mt/with-current-user (mt/user->id :rasta)
        (let [mp         (mt/metadata-provider)
              created-at (lib.metadata/field mp (mt/id :orders :created_at))
              query      (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                             (lib/aggregate (lib/count))
                             (lib/breakout (lib/with-temporal-bucket created-at :month))
                             (lib/limit 12))
              results    (slackbot.query/execute-adhoc-query query)
              png        (#'slackbot.query/generate-adhoc-png results :line)
              image      (bytes->image png)]
          (testing "returns parseable PNG"
            (is (some? image))))))))

(deftest ^:parallel render-dimensions-test
  (testing "render-dimensions calculates width from display type aspect ratios"
    (testing "bar chart uses 2:1 ratio (12:6 default)"
      (is (= {:width 1280 :height 640}
             (#'slackbot.query/render-dimensions :bar))))
    (testing "pie chart uses 3:2 ratio (12:8 default)"
      (is (= {:width 960 :height 640}
             (#'slackbot.query/render-dimensions :pie))))
    (testing "unknown display type falls back to 2:1 ratio"
      (is (= {:width 1280 :height 640}
             (#'slackbot.query/render-dimensions :unknown-type))))))

;;; ------------------------------------------------ Table Blocks ----------------------------------------------------

(deftest ^:parallel format-results-as-table-blocks-test
  (testing "format-results-as-table-blocks creates valid Slack table block structure"
    (let [results {:data {:rows   [[1 "Alice" 100.50]
                                   [2 "Bob" 200.75]]
                          :cols   [{:name "id" :display_name "ID" :base_type :type/Integer}
                                   {:name "name" :display_name "Name" :base_type :type/Text}
                                   {:name "amount" :display_name "Amount" :base_type :type/Float}]}}
          blocks  (slackbot.query/format-results-as-table-blocks results)]
      (testing "returns a vector of blocks"
        (is (vector? blocks))
        (is (pos? (count blocks))))
      (testing "first block is a table block"
        (let [table-block (first blocks)]
          (is (= "table" (:type table-block)))
          (is (contains? table-block :rows))
          (is (contains? table-block :column_settings))))
      (testing "table has header row plus data rows"
        (let [table-block (first blocks)
              rows        (:rows table-block)]
          (is (= 3 (count rows))) ; 1 header + 2 data rows
          (testing "header row has correct values"
            (let [header-row (first rows)]
              (is (= "ID" (get-in header-row [0 :text])))
              (is (= "Name" (get-in header-row [1 :text])))
              (is (= "Amount" (get-in header-row [2 :text])))))))
      (testing "column settings align numeric columns right"
        (let [table-block (first blocks)
              settings    (:column_settings table-block)]
          (is (= "right" (:align (nth settings 0)))) ; ID is integer
          (is (= "left" (:align (nth settings 1))))  ; Name is text
          (is (= "right" (:align (nth settings 2))))))))) ; Amount is float

(deftest ^:parallel format-results-as-table-blocks-test-2
  (testing "format-results-as-table-blocks truncates large results"
    (let [many-rows (vec (repeat 150 [1 "test"]))
          results   {:data {:rows many-rows
                            :cols [{:name "id"} {:name "name"}]}}
          blocks    (slackbot.query/format-results-as-table-blocks results)]
      (testing "table is truncated to 99 data rows plus header"
        (let [table-block (first blocks)
              rows        (:rows table-block)]
          (is (= 100 (count rows)))))
      (testing "includes truncation message"
        (is (= 2 (count blocks)))
        (let [context-block (second blocks)]
          (is (= "context" (:type context-block)))
          (is (= "Showing 99 of 150 rows"
                 (get-in context-block [:elements 0 :text]))))))))

(deftest ^:parallel format-results-as-table-blocks-test-3
  (testing "format-results-as-table-blocks handles scalar (single-cell) results"
    (let [results {:data {:rows [[42]]
                          :cols [{:name "count" :display_name "Count" :base_type :type/Integer}]}}
          blocks  (slackbot.query/format-results-as-table-blocks results)]
      (testing "returns a 1x1 table with header"
        (let [table-block (first blocks)
              rows        (:rows table-block)]
          (is (= 2 (count rows))) ; 1 header + 1 data row
          (is (= "Count" (get-in rows [0 0 :text])))
          (is (= "42" (get-in rows [1 0 :text]))))))))

(deftest ^:parallel format-results-as-table-blocks-test-4
  (testing "format-results-as-table-blocks handles empty results"
    (let [results {:data {:rows []
                          :cols [{:name "count" :display_name "Count" :base_type :type/Integer}]}}
          blocks  (slackbot.query/format-results-as-table-blocks results)]
      (testing "returns no-data block"
        (is (= "No data" (get-in blocks [0 :rows 0 0 :text])))))))

(deftest ^:parallel format-results-as-table-blocks-test-5
  (testing "format-results-as-table-blocks truncates long cell values"
    (binding [slackbot.query/*slack-table-max-cell-length* 20]
      (let [long-text (apply str (repeat 50 "x"))
            results   {:data {:rows [[1 long-text]]
                              :cols [{:name "id" :display_name "ID" :base_type :type/Integer}
                                     {:name "desc" :display_name "Description" :base_type :type/Text}]}}
            blocks    (slackbot.query/format-results-as-table-blocks results)
            cell-text (get-in (first blocks) [:rows 1 1 :text])]
        (is (<= (count cell-text) 20))
        (is (str/ends-with? cell-text "…"))))))

(deftest ^:parallel format-results-as-table-blocks-test-6
  (testing "format-results-as-table-blocks truncates rows to fit character budget"
    (binding [slackbot.query/*slack-table-max-chars* 100]
      (let [results {:data {:rows (vec (repeat 20 ["abcdefghij"]))
                            :cols [{:name "val" :display_name "Value" :base_type :type/Text}]}}
            blocks  (slackbot.query/format-results-as-table-blocks results)
            data-rows (rest (:rows (first blocks)))]
        (testing "does not include all rows"
          (is (< (count data-rows) 20)))
        (testing "includes truncation context block"
          (is (= 2 (count blocks)))
          (is (= "context" (:type (second blocks)))))
        (testing "total cell text fits within character budget"
          (let [total-chars (transduce (comp cat (map (comp count :text)))
                                       + (:rows (first blocks)))]
            (is (<= total-chars 100))))))))

(deftest ^:parallel format-results-as-table-blocks-test-7
  (testing "format-results-as-table-blocks handles FK remapped columns"
    (let [;; Simulate FK remapping: USER_ID is remapped to show USER.NAME
          ;; The data has both USER_ID (raw FK) and NAME (human-readable value from FK target)
          results {:data {:rows [[1 100 "Alice"]
                                 [2 200 "Bob"]]
                          :cols [{:name         "id"
                                  :display_name "ID"
                                  :base_type    :type/Integer}
                                 {:name         "user_id"
                                  :display_name "User ID"
                                  :base_type    :type/Integer
                                  :remapped_to  "user_name"}
                                 {:name         "user_name"
                                  :display_name "User Name"
                                  :base_type    :type/Text
                                  :remapped_from "user_id"}]}}
          blocks  (slackbot.query/format-results-as-table-blocks results)]
      (testing "skips remapped_from column (the duplicate)"
        (let [table-block (first blocks)
              header-row  (first (:rows table-block))]
          ;; Should only have 2 columns: ID and User Name (not 3)
          (is (= 2 (count header-row)))))
      (testing "uses remapped column's display name in header"
        (let [table-block (first blocks)
              header-row  (first (:rows table-block))]
          (is (= "ID" (get-in header-row [0 :text])))
          (is (= "User Name" (get-in header-row [1 :text])))))
      (testing "substitutes remapped values in data rows"
        (let [table-block (first blocks)
              data-rows   (rest (:rows table-block))]
          ;; First row should show "1" and "Alice" (not "100")
          (is (= "1" (get-in (first data-rows) [0 :text])))
          (is (= "Alice" (get-in (first data-rows) [1 :text])))
          ;; Second row should show "2" and "Bob" (not "200")
          (is (= "2" (get-in (second data-rows) [0 :text])))
          (is (= "Bob" (get-in (second data-rows) [1 :text]))))))))

;;; -------------------------------------------- generate-adhoc-output -----------------------------------------------

(deftest generate-adhoc-output-chart-display-test
  (testing "generate-adhoc-output renders chart display types as PNG images"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id))))]
        (testing "bar chart renders as image"
          (let [{:keys [type content]} (slackbot.query/generate-adhoc-output query :display :bar)]
            (is (= :image type))
            (is (bytes? content))
            (is (some? (bytes->image content)))))
        (testing "line chart renders as image"
          (let [{:keys [type content]} (slackbot.query/generate-adhoc-output query :display :line)]
            (is (= :image type))
            (is (bytes? content))))
        (testing "pie chart renders as image"
          (let [{:keys [type content]} (slackbot.query/generate-adhoc-output query :display :pie)]
            (is (= :image type))
            (is (bytes? content))))))))

(deftest generate-adhoc-output-table-display-test
  (testing "generate-adhoc-output renders table display as Slack table blocks"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 5))]
        (testing "table display renders as table blocks"
          (let [{:keys [type content]} (slackbot.query/generate-adhoc-output query :display :table)]
            (is (= :table type))
            (is (vector? content))
            (is (= "table" (:type (first content))))))
        (testing "scalar display renders as table blocks"
          (let [scalar-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                 (lib/aggregate (lib/count)))
                {:keys [type content]} (slackbot.query/generate-adhoc-output scalar-query :display :scalar)]
            (is (= :table type))
            (is (= "table" (:type (first content))))))))))

(deftest generate-adhoc-output-default-display-test
  (testing "generate-adhoc-output defaults to table display"
    (mt/with-current-user (mt/user->id :rasta)
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 3))
            {:keys [type content]} (slackbot.query/generate-adhoc-output query)]
        (is (= :table type))
        (is (vector? content))
        (is (= "table" (:type (first content))))))))

;;; -------------------------------------------- generate-card-output -----------------------------------------------

(deftest generate-card-output-display-type-test
  (testing "generate-card-output returns correct type based on card display"
    (let [mock-results {:data {:cols [{:name "x" :display_name "x" :base_type :type/Integer}]
                               :rows [[1] [2]]}}]
      (mt/with-dynamic-fn-redefs
        [slackbot.query/pulse-card-query-results (constantly mock-results)]
        (testing "supported display types return :image"
          (doseq [display [:bar :line :pie :area :row :scatter :funnel
                           :waterfall :combo :progress :gauge
                           :smartscalar :boxplot :sankey]]
            (testing (str "display type: " display)
              (mt/with-temp [:model/Card {card-id :id} {:display display}]
                (let [result (#'slackbot.query/generate-card-output card-id)]
                  (is (= :image (:type result))))))))
        (testing "unsupported display types return :table"
          (doseq [display [:table :pin_map :state :country :map :pivot :scalar]]
            (testing (str "display type: " display)
              (mt/with-temp [:model/Card {card-id :id} {:display display}]
                (let [result (#'slackbot.query/generate-card-output card-id)]
                  (is (= :table (:type result))))))))))))

(defn- count-query [table]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id table)))
        (lib/aggregate (lib/count)))))

(defn- rendered-card-args
  "The results and render options [[slackbot.query/generate-card-output]] hands the PNG renderer for the card with
  `card-id`, as `{:results _ :options _}`."
  [card-id]
  (let [rendered (atom nil)]
    (mt/with-dynamic-fn-redefs [channel.render/render-pulse-card-to-png (fn [_timezone _card results _width options]
                                                                          (reset! rendered {:results results :options options})
                                                                          (byte-array 0))]
      (mt/with-current-user (mt/user->id :rasta)
        (is (= :image (:type (slackbot.query/generate-card-output card-id))))))
    @rendered))

(deftest generate-card-output-dynamic-goal-test
  (mt/with-temp [:model/Card {goal-id :id} {:dataset_query (count-query :checkins)}
                 :model/Card {card-id :id} {:display                :progress
                                            :dataset_query          (count-query :venues)
                                            :visualization_settings {:progress.goal {:id     goal-id
                                                                                     :type   "card"
                                                                                     :column "count"}}}]
    (testing "a saved chart image gets the values of its dynamic goals (GDGT-3511)"
      (is (=? {:status "completed"
               :data   {:rows [[1000]]}}
              (get-in (rendered-card-args card-id) [:options :channel.render/goal-values "card" (str goal-id)]))))
    (testing "a failure getting the goals still renders the chart"
      (mt/with-dynamic-fn-redefs [dynamic-goals/chart-goal-values (fn [& _] (throw (ex-info "boom" {})))]
        (let [{:keys [results options]} (rendered-card-args card-id)]
          (is (= [[100]] (get-in results [:data :rows])))
          (is (nil? (:channel.render/goal-values options))))))))

(deftest generate-card-output-failed-qp-result-test
  (testing "throws when QP returns :status :failed for table card"
    (mt/with-temp [:model/Card {card-id :id} {:display :table}]
      (mt/with-dynamic-fn-redefs
        [slackbot.query/pulse-card-query-results (constantly {:status :failed
                                                              :error  "Permission denied"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Permission denied"
                              (#'slackbot.query/generate-card-output card-id)))))))

(deftest generate-card-output-failed-qp-result-image-test
  (testing "throws when QP returns :status :failed for image card"
    (mt/with-temp [:model/Card {card-id :id} {:display :bar}]
      (mt/with-dynamic-fn-redefs
        [slackbot.query/pulse-card-query-results (constantly {:status :failed
                                                              :error  "Permission denied"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Permission denied"
                              (#'slackbot.query/generate-card-output card-id)))))))

(deftest ^:parallel generate-adhoc-output-failed-qp-result-test
  (testing "throws when QP returns :status :failed"
    (mt/with-dynamic-fn-redefs
      [slackbot.query/execute-adhoc-query (constantly {:status :failed
                                                       :error  "Table not found"
                                                       :data   {:rows [] :cols []}})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Table not found"
                            (slackbot.query/generate-adhoc-output {:database 1} :display :table))))))

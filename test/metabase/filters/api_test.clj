(ns metabase.filters.api-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.filters.test-util :as filters.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.metabot.test-util :as metabot.tu]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.permissions.metric :as perms.metric]
   [metabase.query-processor :as qp]
   [metabase.query-processor.core :as qp.core]
   [metabase.test :as mt]))

(def ^:private bar-operators
  "Every operator that the filter bar offers for some column."
  (mapv (fn [operator] {:operator operator, :values "single"})
        ["=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" ">" ">=" "<" "<=" "between"
         "true" "false" "is-empty" "not-empty" "is-null" "not-null"]))

(def ^:private rejected
  "An answer that rejects the request, for tests that only look at the prompt."
  (filters.tu/model-answer {:status "rejected", :reason "No column fits.", :filters []}))

(defn- table-query [table]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table)))))

(defn- stage-column
  "The column of stage 0 of `query` whose long display name is `column-name`."
  [query column-name]
  (some #(when (= column-name (:long-display-name (lib/display-info query 0 %))) %)
        (lib/filterable-columns query 0)))

(defn- request-body
  "A request on the `table` query that sends the columns with `column-names`, each with every operator of the bar."
  [prompt table column-names]
  (let [query (table-query table)]
    {:prompt  prompt
     :query   (dissoc query :lib/metadata)
     :stage   0
     :columns (mapv (fn [column-name] {:column (lib/ref (stage-column query column-name)), :operators bar-operators})
                    column-names)}))

(defn- ask-ai!
  "The response of a request on `table` that sends the columns with `column-names`, the model answering `answer`,
  completed by [[filters.tu/model-answer]]."
  [expected-status table column-names answer]
  (metabot.tu/with-fake-llm! [_sent (filters.tu/model-answer answer)]
    (mt/user-http-request :rasta :post expected-status "filter-bar/ask-ai"
                          (request-body "a request" table column-names))))

(defn- row-count [query]
  (-> (qp/process-query (lib/aggregate query (lib/count))) mt/rows ffirst))

(defn- with-returned-filters
  "`query` with the filter clauses of an Ask AI response, normalized from their JSON form by Lib."
  [query {:keys [filters]}]
  (reduce (fn [query clause] (lib/filter query (lib/normalize ::lib.schema.expression/boolean clause)))
          query
          filters))

;;; ------------------------------------------------ Request checks -------------------------------------------------

(deftest ask-ai-requires-authentication-test
  (is (= "Unauthenticated"
         (mt/client :post 401 "filter-bar/ask-ai" (request-body "venues" :venues ["Name"])))))

(deftest ask-ai-rejects-invalid-body-test
  (metabot.tu/with-fake-llm! [sent {:filters []}]
    (testing "a blank prompt"
      (is (=? {:errors {:prompt some?}}
              (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai"
                                    (assoc (request-body "venues" :venues ["Name"]) :prompt "")))))
    (testing "a stage that is not an index"
      (is (=? {:errors {:stage some?}}
              (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai"
                                    (assoc (request-body "venues" :venues ["Name"]) :stage "last")))))
    (testing "a stage that the query does not have"
      (is (=? {:errors {:stage some?}}
              (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai"
                                    (assoc (request-body "venues" :venues ["Name"]) :stage 1)))))
    (testing "a query that is not valid MBQL"
      (is (string? (mt/user-http-request :rasta :post 400 "filter-bar/ask-ai"
                                         (assoc (request-body "venues" :venues ["Name"]) :query {:database (mt/id)})))))
    (is (empty? @sent))))

(deftest ask-ai-ai-disabled-test
  (metabot.tu/with-fake-llm! [sent {:filters []}]
    (mt/with-temporary-setting-values [ai-features-enabled? false]
      (is (=? {:error-code "ai_disabled"}
              (mt/user-http-request :rasta :post 403 "filter-bar/ask-ai" (request-body "venues" :venues ["Name"])))))
    (is (empty? @sent))))

(deftest ask-ai-request-id-test
  (testing "the check and the model call of one request share a request id, and each request gets a fresh one"
    (metabot.tu/with-fake-llm! [_sent rejected]
      (let [request-ids (atom [])]
        (mt/with-dynamic-fn-redefs [metabot.usage/check-usage-limits! (fn [id] (swap! request-ids conj id) nil)]
          (dotimes [_ 2]
            (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "venues" :venues ["Name"]))))
        (let [[check-1 call-1 check-2 call-2] @request-ids]
          (is (= 4 (count @request-ids)))
          (is (string? check-1))
          (is (= check-1 call-1))
          (is (= check-2 call-2))
          (is (not= check-1 check-2)))))))

(deftest ask-ai-query-permissions-test
  (testing "a user who may not run the query gets a 403, and the provider gets no request"
    (metabot.tu/with-fake-llm! [sent {:filters []}]
      (mt/with-no-data-perms-for-all-users!
        (is (string? (mt/user-http-request :rasta :post 403 "filter-bar/ask-ai"
                                           (request-body "venues" :venues ["Name"])))))
      (is (empty? @sent)))))

(deftest ask-ai-rejected-test
  (testing "a rejected answer gets a 422 with the model's reason"
    (is (= {:error-code "rejected", :message "No column has a color."}
           (ask-ai! 422 :products ["Category"] {:status "rejected", :reason "No column has a color.", :filters []}))))
  (testing "a rejected answer without a reason, or an answer with no filters, gets a fixed message"
    (doseq [answer [{:status "rejected", :filters []}
                    {:status "ok", :filters []}]]
      (is (= {:error-code "rejected", :message "Ask AI could not turn this request into filters."}
             (ask-ai! 422 :products ["Category"] answer))))))

(deftest ask-ai-prompt-test
  (metabot.tu/with-fake-llm! [sent rejected]
    (let [body (-> (request-body "cheap widgets" :orders ["Product → Category" "Product → Title" "Quantity"
                                                          "Created At" "User → Latitude"])
                   (update :columns conj {:column    ["field" {"lib/uuid" (str (random-uuid))} Integer/MAX_VALUE]
                                          :operators bar-operators}))]
      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" body)
      (testing "the request goes to the model as data"
        (is (re-find #"<request boundary=\"[^\"]+\">\ncheap widgets\n</request"
                     (-> @sent first :input first :content))))
      (testing "the model sees the columns by key, with the operators that Ask AI can build"
        (is (= [{:key          "c0"
                 :name         "Product → Category"
                 :table        "Products"
                 :type         "text"
                 :operators    ["=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" "is-empty"
                                "not-empty"]
                 :known_values ["Doohickey" "Gadget" "Gizmo" "Widget"]}
                {:key       "c1"
                 :name      "Product → Title"
                 :table     "Products"
                 :type      "text"
                 :operators ["=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" "is-empty"
                             "not-empty"]}
                {:key       "c2"
                 :name      "Quantity"
                 :table     "Orders"
                 :type      "number"
                 :operators ["=" "!=" ">" ">=" "<" "<=" "between" "is-null" "not-null"]}
                {:key       "c3"
                 :name      "Created At"
                 :table     "Orders"
                 :type      "datetime"
                 :operators ["previous" "next" "current" "more-than-ago" "less-than-ago" "on" "before" "after"
                             "on-or-before" "on-or-after" "between" "is-null" "not-null"]}
                {:key       "c4"
                 :name      "User → Latitude"
                 :table     "People"
                 :type      "number"
                 :operators ["=" "!=" ">" ">=" "<" "<=" "between"]}]
               (filters.tu/prompt-columns sent))
            "a title sends no values, a date column gets the date operators, and an unknown ref is dropped")))))

(deftest ask-ai-today-test
  (testing "the user message holds today's date in the zone the query runs in"
    (mt/with-clock #t "2030-05-06T23:30:00Z[UTC]"
      ;; the report timezone only applies on a driver that supports it, so set the zone the query runs in directly
      (mt/with-dynamic-fn-redefs [qp.core/results-timezone-id (constantly "Pacific/Auckland")]
        (metabot.tu/with-fake-llm! [sent rejected]
          (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "a request" :orders ["Quantity"]))
          (is (re-find #"Today is 2030-05-07\." (-> @sent first :input first :content))))))))

(deftest ask-ai-glossary-test
  (mt/with-temp [:model/Glossary _ {:term "Budget qwerty", :definition "A product with a price under 25."}
                 :model/Glossary _ {:term "Azerty margin", :definition "Revenue minus the cost of goods sold."}
                 :model/Glossary _ {:term "Widget", :definition "A small appliance that ships in under two days."}]
    (testing "the model sees the entries that the request uses, without a term that is a stored value"
      (metabot.tu/with-fake-llm! [sent rejected]
        (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                              (request-body "qwerty widgets" :products ["Category" "Price"]))
        (is (= [{:term "Budget qwerty", :definition "A product with a price under 25."}]
               (filters.tu/prompt-glossary sent)))))
    (testing "a request that uses no term sends no glossary"
      (metabot.tu/with-fake-llm! [sent rejected]
        (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                              (request-body "widgets" :products ["Category" "Price"]))
        (is (nil? (filters.tu/prompt-glossary sent)))))))

(deftest ask-ai-date-column-without-operators-test
  (testing "a date column sent with no operators gets the date operators"
    (metabot.tu/with-fake-llm! [sent rejected]
      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                            (assoc-in (request-body "a request" :people ["Birth Date"]) [:columns 0 :operators] []))
      (is (=? [{:name "Birth Date", :type "date", :operators ["previous" "next" "current" "more-than-ago"
                                                              "less-than-ago" "on" "before" "after" "on-or-before"
                                                              "on-or-after" "between" "is-null" "not-null"]}]
              (filters.tu/prompt-columns sent))))))

(deftest ask-ai-values-of-fixed-sets-only-test
  (metabot.tu/with-fake-llm! [sent rejected]
    (testing "a column of names sends no values, even with 100 or fewer"
      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "a request" :venues ["Name"]))
      (is (=? [{:name "Name", :known_values (symbol "nil #_\"key is not present.\"")}]
              (filters.tu/prompt-columns sent))))
    (testing "a source sends its values, a state sends none"
      (reset! sent [])
      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "a request" :people ["Source" "State"]))
      (is (=? [{:name "Source", :known_values ["Affiliate" "Facebook" "Google" "Organic" "Twitter"]}
               {:name "State", :known_values (symbol "nil #_\"key is not present.\"")}]
              (filters.tu/prompt-columns sent))))
    (testing "a field with a data sensitivity label sends no values"
      (mt/with-temp-vals-in-db :model/Field (mt/id :products :category) {:data_sensitivity "PII"}
        (reset! sent [])
        (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" (request-body "a request" :products ["Category"]))
        (is (=? [{:name "Category", :known_values (symbol "nil #_\"key is not present.\"")}]
                (filters.tu/prompt-columns sent)))))))

(deftest ask-ai-only-sent-operators-test
  (metabot.tu/with-fake-llm! [sent rejected]
    (let [body (-> (request-body "cheap" :products ["Price"])
                   (assoc-in [:columns 0 :operators] [{:operator "<" :values "single"}
                                                      {:operator "inside" :values "single"}]))]
      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai" body)
      (is (=? [{:key "c0", :operators ["<"]}] (filters.tu/prompt-columns sent))))))

(deftest ask-ai-legacy-refs-test
  (testing "the request may name its columns with legacy field refs, which is what the frontend's Lib gives"
    (metabot.tu/with-fake-llm! [sent (filters.tu/model-answer
                                      {:filters [{:column "c0" :operator "=" :values ["Widget"]}
                                                 {:column "c1" :operator "<" :values ["30"]}]})]
      (let [body     (assoc (request-body "widgets under 30" :products ["Category" "Price"])
                            :columns [{:column    ["field" (mt/id :products :category) {"base-type" "type/Text"}]
                                       :operators bar-operators}
                                      {:column    ["field" (mt/id :products :price) {"base-type" "type/Float"}]
                                       :operators bar-operators}])
            response (mt/user-http-request :rasta :post 200 "filter-bar/ask-ai" body)]
        (is (=? [{:name "Category"} {:name "Price"}] (filters.tu/prompt-columns sent)))
        (is (=? {:filters [["=" {} ["field" {} (mt/id :products :category)] "Widget"]
                           ["<" {} ["field" {} (mt/id :products :price)] 30]]}
                response))))))

(deftest ask-ai-no-filterable-columns-test
  (metabot.tu/with-fake-llm! [sent {:filters []}]
    (is (=? {:error-code "no_filterable_columns"}
            (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                                  (assoc-in (request-body "big orders" :orders ["Quantity"])
                                            [:columns 0 :operators]
                                            []))))
    (is (empty? @sent))))

(deftest ask-ai-column-sandbox-test
  (testing "a field that a column sandbox hides is not in the prompt"
    (mt/with-dynamic-fn-redefs [perms.metric/sandbox-restricted-fields
                                (fn [table-ids]
                                  (is (= #{(mt/id :products)} table-ids))
                                  {(mt/id :products) #{(mt/id :products :category)}})]
      (metabot.tu/with-fake-llm! [sent rejected]
        (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                              (request-body "cheap widgets" :products ["Category" "Price"]))
        (is (= ["Category"] (map :name (filters.tu/prompt-columns sent))))))))

(deftest ask-ai-implicit-join-permissions-test
  (testing "a column of an implicitly joined table that the user may not query is not in the prompt"
    (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data      :unrestricted
                                                   :create-queries {"PUBLIC" {(mt/id :orders)   :query-builder
                                                                              (mt/id :people)   :query-builder
                                                                              (mt/id :products) :no}}}}
      (metabot.tu/with-fake-llm! [sent rejected]
        (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                              (request-body "a request" :orders ["Quantity" "Product → Category" "User → Source"]))
        (is (= ["Quantity" "User → Source"] (map :name (filters.tu/prompt-columns sent))))))))

(deftest ask-ai-card-values-permissions-test
  (testing "a card on a table that the user may not query sends its column without the table's stored values"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (table-query :products)}]
      (mt/with-all-users-data-perms-graph! {(mt/id) {:view-data :unrestricted, :create-queries :no}}
        (metabot.tu/with-fake-llm! [sent rejected]
          (let [mp    (mt/metadata-provider)
                query (lib/query mp (lib.metadata/card mp card-id))]
            (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                                  (assoc (request-body "a request" :products ["Category"])
                                         :query (dissoc query :lib/metadata))))
          (is (= [["Category" nil]] (map (juxt :name :known_values) (filters.tu/prompt-columns sent)))))))))

(deftest ask-ai-model-metadata-values-test
  (testing "a model's metadata can keep a field's values out of the prompt, but cannot add them"
    (letfn [(prompt-values [name-metadata]
              (let [metadata (mapv #(cond-> % (= "NAME" (:name %)) (merge name-metadata))
                                   (-> (qp/process-query (table-query :venues)) :data :results_metadata :columns))]
                (mt/with-temp [:model/Card {card-id :id} {:type            :model
                                                          :dataset_query   (table-query :venues)
                                                          :result_metadata metadata}]
                  (metabot.tu/with-fake-llm! [sent rejected]
                    (let [mp    (mt/metadata-provider)
                          query (lib/query mp (lib.metadata/card mp card-id))]
                      (mt/user-http-request :rasta :post 422 "filter-bar/ask-ai"
                                            (assoc (request-body "a request" :venues ["Name"])
                                                   :query (dissoc query :lib/metadata))))
                    (:known_values (first (filters.tu/prompt-columns sent)))))))]
      (testing "a model that marks a column of names as a category sends no values"
        (is (nil? (prompt-values {:semantic_type :type/Category}))))
      (mt/with-temp-vals-in-db :model/Field (mt/id :venues :name) {:semantic_type "type/Category"}
        (testing "a model over a category field sends its values"
          (is (= 100 (count (prompt-values {})))))
        (mt/with-temp-vals-in-db :model/Field (mt/id :venues :name) {:data_sensitivity "PII"}
          (testing "a model that marks a field labelled PII as public sends no values"
            (is (nil? (prompt-values {:data_sensitivity :PUBLIC})))))))))

;;; ------------------------------------------- The answer and its clauses -------------------------------------------

(def ^:private use-cases
  "The use cases without dates that the test data has: the request, the table, the sent columns, the model's
  answer, and a function of the columns by name that builds the expected filters with Lib."
  [{:request  "widgets", :table :products, :columns ["Category"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Widget"]}]}
    :expected (fn [{:strs [Category]}] [(lib/= Category "Widget")])}
   {:request  "products in the gizmo category", :table :products, :columns ["Category"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["gizmo"]}]}
    :expected (fn [{:strs [Category]}] [(lib/= Category "Gizmo")])}
   {:request  "people who came from Twitter", :table :people, :columns ["Source"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Twitter"]}]}
    :expected (fn [{:strs [Source]}] [(lib/= Source "Twitter")])}
   {:request  "products cheaper than 30", :table :products, :columns ["Price"]
    :answer   {:filters [{:column "c0" :operator "<" :values ["30"]}]}
    :expected (fn [{:strs [Price]}] [(lib/< Price 30)])}
   {:request  "products rated 4 or more", :table :products, :columns ["Rating"]
    :answer   {:filters [{:column "c0" :operator ">=" :values ["4"]}]}
    :expected (fn [{:strs [Rating]}] [(lib/>= Rating 4)])}
   {:request  "orders with a discount", :table :orders, :columns ["Discount"]
    :answer   {:filters [{:column "c0" :operator "not-null" :values []}]}
    :expected (fn [{:strs [Discount]}] [(lib/not-null Discount)])}
   {:request  "gadgets and gizmos", :table :products, :columns ["Category"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Gadget" "Gizmo"]}]}
    :expected (fn [{:strs [Category]}] [(lib/in Category "Gadget" "Gizmo")])}
   {:request  "people from Twitter in Texas", :table :people, :columns ["Source" "State"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Twitter"]}
                         {:column "c1" :operator "=" :values ["TX"]}]}
    :expected (fn [{:strs [Source State]}] [(lib/= Source "Twitter") (lib/= State "TX")])}
   {:request  "products between 20 and 40 dollars", :table :products, :columns ["Price"]
    :answer   {:filters [{:column "c0" :operator "between" :values ["20" "40"]}]}
    :expected (fn [{:strs [Price]}] [(lib/between Price 20 40)])}
   {:request  "orders of more than 3 items with a discount", :table :orders, :columns ["Quantity" "Discount"]
    :answer   {:filters [{:column "c0" :operator ">" :values ["3"]}
                         {:column "c1" :operator "not-null" :values []}]}
    :expected (fn [{:strs [Quantity Discount]}] [(lib/> Quantity 3) (lib/not-null Discount)])}
   {:request  "people from Twitter or from Texas", :table :people, :columns ["Source" "State"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Twitter"]}
                         {:column "c1" :operator "=" :values ["TX"]}]
               :logic   "0 or 1"}
    :expected (fn [{:strs [Source State]}] [(lib/or (lib/= Source "Twitter") (lib/= State "TX"))])}
   {:request  "widgets under 30 or gizmos over 80", :table :products, :columns ["Category" "Price"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Widget"]}
                         {:column "c1" :operator "<" :values ["30"]}
                         {:column "c0" :operator "=" :values ["Gizmo"]}
                         {:column "c1" :operator ">" :values ["80"]}]
               :logic   "(0 and 1) or (2 and 3)"}
    :expected (fn [{:strs [Category Price]}] [(lib/or (lib/and (lib/= Category "Widget") (lib/< Price 30))
                                                      (lib/and (lib/= Category "Gizmo") (lib/> Price 80)))])}
   {:request  "people from Twitter, or people from Google in Texas", :table :people, :columns ["Source" "State"]
    :answer   {:filters [{:column "c0" :operator "=" :values ["Twitter"]}
                         {:column "c0" :operator "=" :values ["Google"]}
                         {:column "c1" :operator "=" :values ["TX"]}]
               :logic   "0 or (1 and 2)"}
    :expected (fn [{:strs [Source State]}] [(lib/or (lib/= Source "Twitter")
                                                    (lib/and (lib/= Source "Google") (lib/= State "TX")))])}])

(deftest ask-ai-use-cases-test
  (doseq [{:keys [request table columns answer expected]} use-cases]
    (testing request
      (let [query    (table-query table)
            response (ask-ai! 200 table columns answer)
            by-name  (into {} (map (juxt identity #(stage-column query %))) columns)
            filtered (with-returned-filters query response)]
        (is (= (count (expected by-name)) (count (:filters response))))
        (is (pos? (row-count filtered)))
        (is (= (row-count (reduce lib/filter query (expected by-name)))
               (row-count filtered)))))))

(def ^:private date-use-cases
  "The use cases with dates that the test data has, as [[use-cases]] gives them. Today is 2026-12-21."
  [{:request  "orders in the last 30 days", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "previous" :values ["30" "day"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/relative-date-filter-clause created-at -30 :day nil nil nil)])}
   {:request  "orders in the last 45 days", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "previous" :values ["45" "day"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/relative-date-filter-clause created-at -45 :day nil nil nil)])}
   {:request  "orders this month", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "current" :values ["month"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/relative-date-filter-clause created-at 0 :month nil nil nil)])}
   {:request  "orders since 15 January 2019", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "on-or-after" :values ["2019-01-15"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/>= created-at "2019-01-15")])}
   {:request  "orders until 31 March 2019", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "on-or-before" :values ["2019-03-31"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/<= created-at "2019-03-31")])}
   {:request  "orders since 9 am on 15 January 2019", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "on-or-after" :values ["2019-01-15T09:00:00"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/>= created-at "2019-01-15T09:00:00")])}
   {:request  "orders from 15 January 2019 to 10 am on 20 January 2019", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "between" :values ["2019-01-15" "2019-01-20T10:00:00"]}]}
    :expected (fn [{created-at "Created At"}] [(lib/>= created-at "2019-01-15T00:00:00")
                                               (lib/<= created-at "2019-01-20T10:00:00")])}
   {:request  "orders in 2018", :table :orders, :columns ["Created At"]
    :answer   {:filters [{:column "c0" :operator "between" :values ["2018-01-01" "2018-12-31"]}]}
    :expected (fn [{created-at "Created At"}]
                [(lib/specific-date-filter-clause :between created-at
                                                  [(t/local-date "2018-01-01") (t/local-date "2018-12-31")] false)])}
   {:request  "people older than 40", :table :people, :columns ["Birth Date"]
    :answer   {:filters [{:column "c0" :operator "more-than-ago" :values ["40" "year"]}]}
    :expected (fn [{birth-date "Birth Date"}]
                [(lib/specific-date-filter-clause :< birth-date [(t/local-date "1986-12-21")] false)])}])

(deftest ask-ai-date-use-cases-test
  (mt/with-clock #t "2026-12-21T12:00:00Z[UTC]"
    (doseq [{:keys [request table columns answer expected]} date-use-cases]
      (testing request
        (let [query    (table-query table)
              response (ask-ai! 200 table columns answer)
              by-name  (into {} (map (juxt identity #(stage-column query %))) columns)
              filtered (with-returned-filters query response)]
          (testing "the filter bar reads each clause back as a date pill"
            (doseq [f (lib/filters filtered 0)]
              (is (some #(% filtered 0 f) [lib/relative-date-filter-parts
                                           lib/specific-date-filter-parts
                                           lib/exclude-date-filter-parts]))))
          (is (= (row-count (reduce lib/filter query (expected by-name)))
                 (row-count filtered))))))))

(deftest ask-ai-unknown-value-test
  (testing "a value that the complete list of known values lacks is left out"
    (let [response (ask-ai! 200 :products ["Category"] {:filters [{:column "c0" :operator "=" :values ["Gadget" "Toys"]}]})]
      (is (=? {:filters [["=" {} ["field" {} (mt/id :products :category)] "Gadget"]]} response))))
  (testing "a filter left with no known value gets a 422, not a filter that matches no row"
    (is (=? {:error-code "invalid_filters"}
            (ask-ai! 422 :products ["Category"] {:filters [{:column "c0" :operator "=" :values ["Widgets"]}]})))))

(deftest ask-ai-invalid-answer-test
  (testing "an answer with a filter that can't be built gets a 422"
    (is (=? {:error-code "invalid_filters"
             :message    "Some of these filters could not be created with the columns of this question."}
            (ask-ai! 422 :products ["Price"] {:filters [{:column "c0" :operator "contains" :values ["3"]}]}))))
  (testing "an answer with a date amount that is out of range gets a 422"
    (is (=? {:error-code "invalid_filters"}
            (ask-ai! 422 :orders ["Created At"]
                     {:filters [{:column "c0" :operator "more-than-ago" :values ["9999999999" "year"]}]}))))
  (testing "an answer whose logic leaves out a filter gets a 422, and its filters are not joined with and"
    (is (=? {:error-code "invalid_filters"}
            (ask-ai! 422 :products ["Price"] {:filters [{:column "c0" :operator "<" :values ["30"]}
                                                        {:column "c0" :operator ">" :values ["80"]}]
                                              :logic   "0"}))))
  (testing "an answer without a logic is an error, because the model may have forgotten an `or`"
    (metabot.tu/with-fake-llm! [_sent (dissoc (filters.tu/model-answer
                                               {:filters [{:column "c0" :operator "<" :values ["30"]}
                                                          {:column "c0" :operator ">" :values ["80"]}]})
                                              :logic)]
      (is (=? {:error-code "structured-output-invalid"}
              (mt/user-http-request :rasta :post 502 "filter-bar/ask-ai"
                                    (request-body "a request" :products ["Price"]))))))
  (testing "an answer that does not match the answer schema gets the error of the model call"
    (is (=? {:error-code string?}
            (ask-ai! 502 :products ["Price"] {:filters [{:column "c0" :operator "<"}]})))))
